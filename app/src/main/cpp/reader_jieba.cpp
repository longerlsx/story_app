#include <jni.h>
#include <fstream>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>
#include "cppjieba/QuerySegment.hpp"

namespace {
// All text reaching this boundary is BMP Chinese/punctuation. Modified UTF-8
// from JNI therefore has the same bytes as the UTF-8 accepted by cppjieba.
std::string readString(JNIEnv* env, jstring value) {
    if (value == nullptr) throw std::invalid_argument("Missing Chinese frontend input");
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) throw std::runtime_error("Cannot read Chinese frontend input");
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

// The speech frontend uses these two segmenters. Constructing Jieba itself
// also parses keyword-extraction dictionaries during every cold start.
struct ReaderSegmenter {
    explicit ReaderSegmenter(const std::string& path)
        : dictionary(path + "jieba.dict.utf8", path + "user.dict.utf8"),
          model(path + "hmm_model.utf8"),
          tagger(&dictionary, &model),
          search(&dictionary, &model) {}

    cppjieba::DictTrie dictionary;
    cppjieba::HMMModel model;
    cppjieba::MixSegment tagger;
    cppjieba::QuerySegment search;
};

ReaderSegmenter& reader(jlong handle) {
    if (handle == 0) throw std::runtime_error("Chinese frontend is closed");
    return *reinterpret_cast<ReaderSegmenter*>(handle);
}

void reportError(JNIEnv* env, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type != nullptr) {
        env->ThrowNew(type, message);
        env->DeleteLocalRef(type);
    }
}

jobjectArray strings(JNIEnv* env, const std::vector<std::string>& values) {
    jclass type = env->FindClass("java/lang/String");
    if (type == nullptr) return nullptr;
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(values.size()), type, nullptr);
    env->DeleteLocalRef(type);
    if (result == nullptr) return nullptr;
    for (size_t index = 0; index < values.size(); ++index) {
        jstring value = env->NewStringUTF(values[index].c_str());
        if (value == nullptr) return nullptr;
        env->SetObjectArrayElement(result, static_cast<jsize>(index), value);
        env->DeleteLocalRef(value);
        if (env->ExceptionCheck()) return nullptr;
    }
    return result;
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_longerlsx_storyapp_feature_reader_tts_MnnChineseJieba_nativeCreate(
    JNIEnv* env, jobject, jstring directory) {
    try {
        const std::string path = readString(env, directory) + "/";
        for (const auto* name : {"jieba.dict.utf8", "hmm_model.utf8", "user.dict.utf8"}) {
            if (!std::ifstream(path + name).good()) throw std::runtime_error("Missing Chinese segmentation dictionary");
        }
        auto instance = std::make_unique<ReaderSegmenter>(path);
        return reinterpret_cast<jlong>(instance.release());
    } catch (const std::exception& error) { reportError(env, error.what()); }
    catch (...) { reportError(env, "Chinese frontend initialization failed"); }
    return 0;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_longerlsx_storyapp_feature_reader_tts_MnnChineseJieba_nativeTag(
    JNIEnv* env, jobject, jlong handle, jstring input) {
    try {
        std::vector<std::pair<std::string, std::string>> tagged;
        reader(handle).tagger.Tag(readString(env, input), tagged);
        std::vector<std::string> result;
        result.reserve(tagged.size());
        for (const auto& item : tagged) result.emplace_back(item.first + "\t" + item.second);
        return strings(env, result);
    } catch (const std::exception& error) { reportError(env, error.what()); }
    catch (...) { reportError(env, "Chinese segmentation failed"); }
    return nullptr;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_longerlsx_storyapp_feature_reader_tts_MnnChineseJieba_nativeCutForSearch(
    JNIEnv* env, jobject, jlong handle, jstring input) {
    try {
        std::vector<std::string> result;
        reader(handle).search.Cut(readString(env, input), result, true);
        return strings(env, result);
    } catch (const std::exception& error) { reportError(env, error.what()); }
    catch (...) { reportError(env, "Chinese search segmentation failed"); }
    return nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_longerlsx_storyapp_feature_reader_tts_MnnChineseJieba_nativeRelease(
    JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<ReaderSegmenter*>(handle);
}
