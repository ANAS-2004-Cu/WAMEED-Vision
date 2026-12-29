"""Pre-renders every fixed Arabic sentence the app can speak into assets/voice (Supertonic 3, offline).

Usage: python3 -I tools/generate_voice_clips.py <unpacked sherpa-onnx-supertonic-3-tts-int8 dir> [speaker-id]
Needs: pip install sherpa-onnx soundfile numpy. Model licence: see the model directory's LICENSE (OpenRAIL-M).
"""
import pathlib
import re
import sys

import numpy as np
import sherpa_onnx as so
import soundfile as sf

ROOT = pathlib.Path(__file__).resolve().parent.parent
APP = ROOT / "app/src/main/kotlin/com/wameed/vision"
OUT = ROOT / "app/src/main/assets/voice"
ARABIC = re.compile("[\u0600-\u06FF]")


def sentences():
    source = "\n".join(p.read_text(encoding="utf-8") for p in sorted(APP.glob("*.kt")))
    table = source.split("arabicLabels = mapOf(")[1].split("\n    )")[0]
    labels = sorted(set(re.findall(r'to "([^"]+)"', table))) + ["عائق"]
    directions = ["قدامك", "يميل شمال", "على الشمال", "يميل يمين", "على اليمين", "فوق", "على الأرض"]
    found = [" ".join(filter(None, (label, way, near)))
             for label in labels for way in directions for near in ("", "قريب", "قريب جداً")]
    # Every other fixed message is an Arabic literal without interpolation in the app sources.
    found += [s for s in re.findall(r'"([^"\n$]+)"', source) if ARABIC.search(s.strip("، ")) and " " in s.strip()]
    return list(dict.fromkeys(found))


def main():
    model = pathlib.Path(sys.argv[1])
    speaker = int(sys.argv[2]) if len(sys.argv) > 2 else 0
    parts = {k: str(model / f"{k}.int8.onnx")
             for k in ("duration_predictor", "text_encoder", "vector_estimator", "vocoder")}
    tts = so.OfflineTts(so.OfflineTtsConfig(model=so.OfflineTtsModelConfig(num_threads=4,
        supertonic=so.OfflineTtsSupertonicModelConfig(tts_json=str(model / "tts.json"),
            unicode_indexer=str(model / "unicode_indexer.bin"), voice_style=str(model / "voice.bin"), **parts))))
    OUT.mkdir(parents=True, exist_ok=True)
    for old in OUT.glob("*.ogg"):
        old.unlink()
    index = []
    for number, text in enumerate(sentences()):
        config = so.GenerationConfig()
        config.sid, config.num_steps, config.speed, config.extra = speaker, 12, 1.05, {"lang": "ar"}
        audio = tts.generate(text + ".", config)
        name = f"v{number:04d}.ogg"
        sf.write(OUT / name, np.array(audio.samples, dtype=np.float32), audio.sample_rate,
                 format="OGG", subtype="VORBIS")
        index.append(f"{text}\t{name}")
    (OUT / "index.tsv").write_text("\n".join(index) + "\n", encoding="utf-8")
    print(len(index), "clips")


if __name__ == "__main__":
    main()
