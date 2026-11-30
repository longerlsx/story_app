#include <jni.h>
#include <MNN/expr/ExprCreator.hpp>
#include <MNN/expr/Module.hpp>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <fstream>
#include <memory>
#include <mutex>
#include <numeric>
#include <random>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <vector>

namespace {
using namespace MNN::Express;
using Runtime = Executor::RuntimeManager;
using ModulePtr = std::unique_ptr<Module, decltype(&Module::destroy)>;
constexpr int kChannels = 192;
constexpr int kBertChannels = 1024;
constexpr int kMaxTokens = 256;
constexpr int kMaxPhones = 1024;
// 2048 * 512 / 44100 = 23.8 seconds. Reject before decoder workspace allocation.
constexpr int kMaxAudioFrames = 2048;

void require(bool valid, const std::string& message) {
    if (!valid) throw std::invalid_argument(message);
}

template <typename T>
VARP tensor(const std::vector<T>& values, const std::vector<int>& shape) {
    size_t count = 1;
    for (int dimension : shape) count *= dimension;
    require(count == values.size(), "MNN input tensor shape mismatch");
    // _Const copies the source. No caller-owned buffers escape this function.
    auto value = _Const(values.data(), shape, NCHW, halide_type_of<T>());
    if (value.get() == nullptr) throw std::runtime_error("MNN input allocation failed");
    return value;
}

std::vector<float> copyOutput(VARP value, const std::vector<int>& shape,
                              const char* name) {
    if (value.get() == nullptr) throw std::runtime_error(std::string(name) + " missing");
    // Make any packed tensor contiguous before reading its logical elements.
    value = _Convert(value, NCHW);
    const auto* info = value->getInfo();
    if (!info || info->dim != shape || info->type != halide_type_of<float>()) {
        throw std::runtime_error(std::string(name) + " has unexpected shape/type");
    }
    const auto* data = value->readMap<float>();
    if (!data) throw std::runtime_error(std::string(name) + " could not be read");
    std::vector<float> result(data, data + info->size);
    if (!std::all_of(result.begin(), result.end(), [](float v) { return std::isfinite(v); })) {
        throw std::runtime_error(std::string(name) + " contains non-finite values");
    }
    // Keep independent storage: another module can reuse shared-runtime memory.
    return result;
}

std::vector<int> readInts(JNIEnv* env, jintArray array, int maximum, const char* name) {
    require(array != nullptr, std::string(name) + " is null");
    int count = env->GetArrayLength(array);
    require(count > 0 && count <= maximum, std::string(name) + " length out of bounds");
    std::vector<int> result(count);
    static_assert(sizeof(jint) == sizeof(int));
    env->GetIntArrayRegion(array, 0, count, result.data());
    if (env->ExceptionCheck()) throw std::runtime_error("Could not copy JNI input");
    return result;
}

void checkRange(const std::vector<int>& values, int exclusiveMax, const char* name) {
    require(std::all_of(values.begin(), values.end(), [exclusiveMax](int value) {
        return value >= 0 && value < exclusiveMax;
    }), std::string(name) + " value out of bounds");
}

struct Inputs {
    std::vector<int> phones, tones, languages, tokens, word2ph;
    Inputs(JNIEnv* env, jintArray p, jintArray t, jintArray l, jintArray b, jintArray w)
        : phones(readInts(env, p, kMaxPhones, "phones")),
          tones(readInts(env, t, kMaxPhones, "tones")),
          languages(readInts(env, l, kMaxPhones, "languages")),
          tokens(readInts(env, b, kMaxTokens, "bertTokens")),
          word2ph(readInts(env, w, kMaxTokens, "word2ph")) {
        require(phones.size() == tones.size() && phones.size() == languages.size(),
                "Phone, tone and language lengths differ");
        require(tokens.size() == word2ph.size(), "BERT token and word2ph lengths differ");
        checkRange(phones, 112, "phones");
        checkRange(tones, 11, "tones");
        checkRange(languages, 3, "languages");
        checkRange(tokens, 21128, "bertTokens");
        checkRange(word2ph, kMaxPhones + 1, "word2ph");
        require(std::accumulate(word2ph.begin(), word2ph.end(), 0) == static_cast<int>(phones.size()),
                "word2ph does not cover all phones");
    }
};

class Engine {
public:
    explicit Engine(const std::string& directory) {
        MNN::BackendConfig backend;
        backend.precision = MNN::BackendConfig::Precision_High;
        MNN::ScheduleConfig schedule;
        schedule.type = MNN_FORWARD_CPU;
        schedule.numThread = 2;
        schedule.backendConfig = &backend;
        runtime_.reset(Runtime::createRuntimeManager(schedule), Runtime::destroy);
        if (!runtime_) throw std::runtime_error("Could not create MNN CPU runtime");
        // All-Low produced non-finite encoder output in the Android comparison.
        // Keep text/encoder/duration High; only reverse Flow + decoder use Low.
        backend.precision = MNN::BackendConfig::Precision_Low;
        decodeRuntime_.reset(Runtime::createRuntimeManager(schedule), Runtime::destroy);
        if (!decodeRuntime_) throw std::runtime_error("Could not create MNN decoder runtime");
        bert_ = load(directory, "bert-distilled-voine.mnn",
                     {"input_ids", "attention_mask"}, {"hidden_state"}, runtime_);
        encoder_ = load(directory, "enc.mnn",
                        {"phones", "lengths", "sid", "tone", "language", "bert", "ja_bert"},
                        {"x", "m", "logs", "mask", "g"}, runtime_);
        duration_ = load(directory, "duration.mnn", {"x", "mask", "g", "noise"}, {"logw"}, runtime_);
        decoder_ = load(directory, "decode.mnn", {"z_p", "ymask", "g"}, {"pcm"}, decodeRuntime_);
    }

    std::vector<float> generate(const Inputs& input) {
        const int n = static_cast<int>(input.tokens.size());
        const int t = static_cast<int>(input.phones.size());
        std::vector<float> bertFeatures;
        {
            auto outputs = bert_->onForward({tensor(input.tokens, {1, n}),
                                             tensor(std::vector<int>(n, 1), {1, n})});
            require(outputs.size() == 1, "BERT output count mismatch");
            auto hidden = copyOutput(outputs[0], {1, n, kBertChannels}, "BERT hidden_state");
            bertFeatures.resize(kBertChannels * t);
            int phone = 0;
            for (int token = 0; token < n; ++token) {
                for (int repeat = 0; repeat < input.word2ph[token]; ++repeat, ++phone) {
                    for (int c = 0; c < kBertChannels; ++c) {
                        bertFeatures[c * t + phone] = hidden[token * kBertChannels + c];
                    }
                }
            }
        }
        // The distilled model already emits the teacher feature representation.
        // Do not add the unrelated Voine 2.3 mean/L2/clamp transformation here.
        std::vector<float> x, means, logs, mask, speaker;
        {
            auto outputs = encoder_->onForward({
                tensor(input.phones, {1, t}), tensor(std::vector<int>{t}, {1}),
                tensor(std::vector<int>{7}, {1}), tensor(input.tones, {1, t}),
                tensor(input.languages, {1, t}), tensor(bertFeatures, {1, kBertChannels, t}),
                tensor(std::vector<float>(768 * t, 0), {1, 768, t})});
            require(outputs.size() == 5, "Encoder output count mismatch");
            x = copyOutput(outputs[0], {1, kChannels, t}, "Encoder x");
            means = copyOutput(outputs[1], {1, kChannels, t}, "Encoder means");
            logs = copyOutput(outputs[2], {1, kChannels, t}, "Encoder logs");
            mask = copyOutput(outputs[3], {1, 1, t}, "Encoder mask");
            speaker = copyOutput(outputs[4], {1, 256, 1}, "Encoder speaker");
        }
        std::vector<float>().swap(bertFeatures);
        std::vector<float> logw;
        {
            std::vector<float> noise(2 * t);
            for (float& sample : noise) sample = normal_(random_);
            // The exported duration graph already applies noiseW=.8 and SDP=.2.
            auto outputs = duration_->onForward({tensor(x, {1, kChannels, t}),
                tensor(mask, {1, 1, t}), tensor(speaker, {1, 256, 1}), tensor(noise, {1, 2, t})});
            require(outputs.size() == 1, "Duration output count mismatch");
            logw = copyOutput(outputs[0], {1, 1, t}, "Duration logw");
        }
        std::vector<float>().swap(x);
        std::vector<int> durations(t);
        int frames = 0;
        for (int i = 0; i < t; ++i) {
            require(mask[i] >= 0 && mask[i] <= 1, "Invalid encoder mask");
            double value = std::ceil(std::exp(static_cast<double>(logw[i])) * mask[i]);
            require(std::isfinite(value) && value >= 0 && value <= kMaxAudioFrames - frames,
                    "Predicted audio exceeds the safe segment length");
            durations[i] = static_cast<int>(value);
            frames += durations[i];
        }
        require(frames > 0, "Duration model produced empty audio");
        std::vector<float> latent(kChannels * frames);
        for (int c = 0; c < kChannels; ++c) {
            int target = c * frames;
            for (int i = 0; i < t; ++i) {
                const float mean = means[c * t + i];
                const float scale = std::exp(logs[c * t + i]) * 0.6f;
                require(std::isfinite(scale), "Invalid decoder latent scale");
                for (int repeat = 0; repeat < durations[i]; ++repeat) {
                    float value = mean + normal_(random_) * scale;
                    require(std::isfinite(value), "Invalid decoder latent value");
                    latent[target++] = value;
                }
            }
        }
        auto outputs = decoder_->onForward({tensor(latent, {1, kChannels, frames}),
            tensor(std::vector<float>(frames, 1), {1, 1, frames}),
            tensor(speaker, {1, 256, 1})});
        require(outputs.size() == 1, "Decoder output count mismatch");
        auto pcm = copyOutput(outputs[0], {1, 1, frames * 512}, "Decoder PCM");
        require(std::any_of(pcm.begin(), pcm.end(), [](float v) { return std::abs(v) > 1e-8f; }),
                "Decoder produced silent audio");
        return pcm;
    }

private:
    ModulePtr load(const std::string& directory, const char* filename,
                   const std::vector<std::string>& inputs, const std::vector<std::string>& outputs,
                   const std::shared_ptr<Runtime>& runtime) {
        const auto path = directory + "/" + filename;
        if (!std::ifstream(path, std::ios::binary).good()) {
            throw std::runtime_error(std::string("Missing MNN model: ") + filename);
        }
        Module::Config config;
        config.shapeMutable = true;
        ModulePtr result(Module::load(inputs, outputs, path.c_str(), runtime, &config), Module::destroy);
        if (!result) throw std::runtime_error(std::string("Could not load MNN model: ") + filename);
        result->setIsTraining(false);
        return result;
    }

    // Destruction order matters: modules release before both persistent runtimes.
    std::shared_ptr<Runtime> runtime_;
    std::shared_ptr<Runtime> decodeRuntime_;
    ModulePtr bert_{nullptr, Module::destroy}, encoder_{nullptr, Module::destroy};
    ModulePtr duration_{nullptr, Module::destroy}, decoder_{nullptr, Module::destroy};
    std::mt19937 random_{114514};
    std::normal_distribution<float> normal_{0, 1};
};

// IDs avoid use-after-free if a cancelled Kotlin owner accidentally reuses a handle.
// Kotlin also serializes lifecycle, but the native boundary must remain safe itself.
std::mutex enginesMutex;
std::unordered_map<jlong, std::unique_ptr<Engine>> engines;
jlong nextHandle = 1;

void throwJava(JNIEnv* env, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type) env->ThrowNew(type, message);
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_longerlsx_storyapp_feature_reader_tts_MnnReaderNative_nativeCreate(
        JNIEnv* env, jobject, jstring modelDirectory) {
    try {
        require(modelDirectory != nullptr, "Model directory is null");
        const char* chars = env->GetStringUTFChars(modelDirectory, nullptr);
        if (!chars) return 0;
        std::string path;
        try { path = chars; } catch (...) {
            env->ReleaseStringUTFChars(modelDirectory, chars);
            throw;
        }
        env->ReleaseStringUTFChars(modelDirectory, chars);
        std::lock_guard<std::mutex> lock(enginesMutex);
        auto engine = std::make_unique<Engine>(path);
        const jlong handle = nextHandle++;
        engines.emplace(handle, std::move(engine));
        return handle;
    } catch (const std::exception& error) { throwJava(env, error.what()); }
      catch (...) { throwJava(env, "Unexpected MNN initialization failure"); }
    return 0;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_longerlsx_storyapp_feature_reader_tts_MnnReaderNative_nativeGenerate(
        JNIEnv* env, jobject, jlong handle, jintArray phones, jintArray tones,
        jintArray languages, jintArray bertTokens, jintArray word2ph) {
    try {
        Inputs input(env, phones, tones, languages, bertTokens, word2ph);
        std::lock_guard<std::mutex> lock(enginesMutex);
        auto found = engines.find(handle);
        require(found != engines.end(), "MNN engine is closed or unavailable");
        auto pcm = found->second->generate(input);
        auto result = env->NewFloatArray(static_cast<jsize>(pcm.size()));
        if (!result) return nullptr;
        env->SetFloatArrayRegion(result, 0, static_cast<jsize>(pcm.size()), pcm.data());
        return env->ExceptionCheck() ? nullptr : result;
    } catch (const std::exception& error) { throwJava(env, error.what()); }
      catch (...) { throwJava(env, "Unexpected MNN synthesis failure"); }
    return nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_longerlsx_storyapp_feature_reader_tts_MnnReaderNative_nativeRelease(
        JNIEnv* env, jobject, jlong handle) {
    try {
        std::lock_guard<std::mutex> lock(enginesMutex);
        engines.erase(handle);
    } catch (const std::exception& error) { throwJava(env, error.what()); }
      catch (...) { throwJava(env, "Unexpected MNN release failure"); }
}
