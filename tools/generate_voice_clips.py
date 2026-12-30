"""Pre-renders every fixed Arabic sentence the app can speak into assets/voice, in an Egyptian voice.

Voice: huggingface.co/oddadmix/tiny-voca-neural-egyptian-code-switching (Apache-2.0), male speaker.
Its pronunciation front end is the espeak-ng "arz" fork shipped with the model (GPL-3.0, used only while
recording; nothing of it goes into the app). Build it from its top folder, including the `data` target.

Usage: ARZ_ESPEAK_ROOT=<espeak build dir> python3 tools/generate_voice_clips.py <model dir>
Needs: pip install torch numpy soundfile

The committed clips had one extra step: sentences a recognizer misheard were re-rendered at other speeds and
spellings and the clearest take was kept. Re-running this script keeps them; delete a clip to redo it.
"""
import os
import pathlib
import re
import sys

import numpy as np
import soundfile as sf

ROOT = pathlib.Path(__file__).resolve().parent.parent
APP = ROOT / "app/src/main/kotlin/com/wameed/vision"
OUT = ROOT / "app/src/main/assets/voice"
ARABIC = re.compile("[\u0600-\u06FF]")


def sentences():
    source = "\n".join(p.read_text(encoding="utf-8") for p in sorted(APP.glob("*.kt")))
    table = source.split("arabicLabels = mapOf(")[1].split("\n    )")[0]
    labels = sorted(set(re.findall(r'to "([^"]+)"', table))) + ["حاجة"]
    directions = ["قدامك", "ناحية الشمال شوية", "على الشمال", "ناحية اليمين شوية", "على اليمين", "فوق", "على الأرض"]
    found = [" ".join(filter(None, (label, way, near)))
             for label in labels for way in directions for near in ("", "قريب", "قريب جداً")]
    # Every other fixed message is an Arabic literal without interpolation in the app sources.
    found += [s for s in re.findall(r'"([^"\n$]+)"', source) if ARABIC.search(s.strip("، ")) and " " in s.strip()]
    return list(dict.fromkeys(found))


def main():
    model_dir = pathlib.Path(sys.argv[1]).resolve()
    os.environ["DIZIONE_DATA"] = str(model_dir / "phonemizer")
    sys.path.insert(0, str(model_dir / "code"))
    import tiny_voca_neural as tvn

    model = tvn.load(str(model_dir / "tiny-voca-neural-egyptian-code-switching.pt"))
    OUT.mkdir(parents=True, exist_ok=True)
    # Sentences already recorded keep their take; only new ones are rendered and unused ones removed.
    table = OUT / "index.tsv"
    known = dict(line.split("\t") for line in table.read_text(encoding="utf-8").splitlines()) if table.exists() else {}
    wanted = sentences()
    kept = {text: name for text, name in known.items() if text in wanted and (OUT / name).exists()}
    for old in OUT.glob("*.ogg"):
        if old.name not in kept.values():
            old.unlink()
    index, number = [], 0
    for text in wanted:
        name = kept.get(text)
        if name is None:
            while (OUT / f"v{number:04d}.ogg").exists():
                number += 1
            name = f"v{number:04d}.ogg"
            audio = np.asarray(tvn.speak(model, text + ".", "arzcs_male"), dtype=np.float32)
            sf.write(OUT / name, audio, 24000, format="OGG", subtype="VORBIS")
        index.append(f"{text}\t{name}")
    (OUT / "index.tsv").write_text("\n".join(index) + "\n", encoding="utf-8")
    print(len(index), "clips")


if __name__ == "__main__":
    main()
