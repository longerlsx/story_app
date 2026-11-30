#!/usr/bin/env python3
"""Build the Android BV2 1.1.1 Chinese lexicon from the audition's pypinyin.

Run with the pinned bv2-audition-py310 interpreter. No model inference is done.
The acoustic phones and tone rules come from the same official source archive
used for the exported MNN models; Voine supplies the cppjieba dictionary files.
"""
import argparse
import ast
import hashlib
import json
from pathlib import Path
import shutil
import tarfile

import pypinyin
from pypinyin import Style, lazy_pinyin
from pypinyin.constants import PHRASES_DICT, PINYIN_DICT


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-archive", type=Path, required=True)
    parser.add_argument("--voine-source", type=Path, required=True)
    parser.add_argument("--vocab", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    output = args.output
    output.mkdir(parents=True, exist_ok=True)
    with tarfile.open(args.source_archive) as archive:
        def source(name):
            member = next(m for m in archive.getmembers() if m.name.endswith("/text/" + name))
            return archive.extractfile(member).read().decode("utf-8")
        mapping = dict(line.strip().split("\t") for line in source("opencpop-strict.txt").splitlines() if line.strip())
        neutral_sets = {}
        for node in ast.walk(ast.parse(source("tone_sandhi.py"))):
            if isinstance(node, ast.Assign) and isinstance(node.targets[0], ast.Attribute):
                key = node.targets[0].attr
                if key in ("must_neural_tone_words", "must_not_neural_tone_words"):
                    neutral_sets[key] = sorted(ast.literal_eval(node.value))

    def pronunciation(word):
        initials = lazy_pinyin(word, style=Style.INITIALS, neutral_tone_with_five=True)
        finals = lazy_pinyin(word, style=Style.FINALS_TONE3, neutral_tone_with_five=True)
        if len(initials) != len(word) or len(finals) != len(word):
            return None
        result = []
        for initial, final in zip(initials, finals):
            if not final or final[-1] not in "12345":
                return None
            syllable, tone = final[:-1], final[-1]
            if initial:
                spelling = initial + {"uei": "ui", "iou": "iu", "uen": "un"}.get(syllable, syllable)
            else:
                spelling = {"ing": "ying", "i": "yi", "in": "yin", "u": "wu"}.get(syllable)
                if spelling is None:
                    spelling = {"v": "yu", "e": "e", "i": "y", "u": "w"}.get(syllable[:1], syllable[:1]) + syllable[1:]
            if spelling not in mapping:
                return None
            result.append(mapping[spelling].replace(" ", ",") + ":" + tone)
        return " ".join(result)

    # Only BMP Han are accepted by this Chinese BERT/phoneme frontend. Others
    # remain local unsupported characters rather than causing whole-unit failure.
    keys = {chr(cp) for cp in PINYIN_DICT if 0x4E00 <= cp <= 0x9FFF}
    keys.update(word for word in PHRASES_DICT if all(0x4E00 <= ord(c) <= 0x9FFF for c in word))
    supported = set()
    entries = 0
    with (output / "lexicon.tsv").open("w", encoding="utf-8") as handle:
        handle.write("@neutral\t" + " ".join(neutral_sets["must_neural_tone_words"]) + "\n")
        handle.write("@nonneutral\t" + " ".join(neutral_sets["must_not_neural_tone_words"]) + "\n")
        for word in sorted(keys):
            reading = pronunciation(word)
            if reading is None:
                continue
            handle.write(word + "\t" + reading + "\n")
            entries += 1
            if len(word) == 1:
                supported.add(ord(word))
    supported.update(map(ord, "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz，。！？；：、…,.!?;:'\"-—～~()（）[]【】「」《》"))
    (output / "supported-codepoints.txt").write_text("\n".join(f"{cp:X}" for cp in sorted(supported)) + "\n", encoding="utf-8")
    shutil.copyfile(args.vocab, output / "vocab.txt")
    dictionaries = args.voine_source / "text-preprocess/src/main/assets/preprocess/zh/dict"
    (output / "dict").mkdir(exist_ok=True)
    for name in ("jieba.dict.utf8", "hmm_model.utf8", "user.dict.utf8", "idf.utf8", "stop_words.utf8"):
        shutil.copyfile(dictionaries / name, output / "dict" / name)
    metadata = {"bv2": "1.1.1", "pypinyin": pypinyin.__version__, "entries": entries,
                "source_archive_sha256": hashlib.sha256(args.source_archive.read_bytes()).hexdigest(),
                "vocab_sha256": hashlib.sha256(args.vocab.read_bytes()).hexdigest(),
                "chinese_language_id": 0, "chinese_tone_offset": 0}
    (output / "manifest.json").write_text(json.dumps(metadata, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(metadata, ensure_ascii=False))


if __name__ == "__main__":
    main()
