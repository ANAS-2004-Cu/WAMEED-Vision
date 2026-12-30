"""Converts an Egyptian Arabic Whisper fine-tune into the int8 ONNX files the app's recognizer loads.

Model: huggingface.co/IbrahimAmin/code-switched-egyptian-arabic-whisper-small (Apache-2.0).
The ONNX export is sherpa-onnx's own script (scripts/whisper/export-onnx.py); this only feeds it the fine-tuned
weights. The result is about 0.3 GB, too large for git, so build the app after running this once.

Usage: python3 tools/convert_egyptian_whisper.py <path to export-onnx.py>
Needs: pip install torch openai-whisper onnx onnxruntime transformers
"""
import functools
import importlib.util
import os
import pathlib
import shutil
import sys
import tempfile

import torch
import whisper
from transformers import WhisperForConditionalGeneration

MODEL = "IbrahimAmin/code-switched-egyptian-arabic-whisper-small"
NAME = "egyptian-small"
ASSETS = pathlib.Path(__file__).resolve().parent.parent / "app/src/main/assets/models/whisper"

# Hugging Face layer names on the left, openai-whisper's on the right.
RENAMES = [
    ("self_attn_layer_norm", "attn_ln"), ("encoder_attn_layer_norm", "cross_attn_ln"),
    ("final_layer_norm", "mlp_ln"), ("self_attn", "attn"), ("encoder_attn", "cross_attn"),
    ("q_proj", "query"), ("k_proj", "key"), ("v_proj", "value"), ("out_proj", "out"),
    ("fc1", "mlp.0"), ("fc2", "mlp.2"), (".layers.", ".blocks."),
    ("embed_positions.weight", "positional_embedding"), ("embed_tokens", "token_embedding"),
    ("encoder.layer_norm", "encoder.ln_post"), ("decoder.layer_norm", "decoder.ln"),
]


def openai_model():
    source = WhisperForConditionalGeneration.from_pretrained(MODEL, torch_dtype=torch.float32)
    c = source.config
    dims = whisper.model.ModelDimensions(
        n_mels=c.num_mel_bins, n_audio_ctx=c.max_source_positions, n_audio_state=c.d_model,
        n_audio_head=c.encoder_attention_heads, n_audio_layer=c.encoder_layers, n_vocab=c.vocab_size,
        n_text_ctx=c.max_target_positions, n_text_state=c.d_model,
        n_text_head=c.decoder_attention_heads, n_text_layer=c.decoder_layers,
    )
    state = {}
    for key, value in source.model.state_dict().items():
        for old, new in RENAMES:
            key = key.replace(old, new)
        if key == "encoder.positional_embedding.weight":
            key = "encoder.positional_embedding"
        if key == "decoder.positional_embedding.weight":
            key = "decoder.positional_embedding"
        state[key] = value
    model = whisper.model.Whisper(dims)
    missing, unexpected = model.load_state_dict(state, strict=False)
    if missing or unexpected:
        raise SystemExit(f"weights do not match: missing={missing[:5]} unexpected={unexpected[:5]}")
    return model


def main():
    spec = importlib.util.spec_from_file_location("export_onnx", pathlib.Path(sys.argv[1]).resolve())
    export = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(export)
    model = openai_model()
    # The script predates torch's new exporter and relies on the classic one.
    torch.onnx.export = functools.partial(torch.onnx.export, dynamo=False)
    export.load_model = lambda name: model
    export.get_args = lambda: type("Args", (), {"model": NAME})()
    with tempfile.TemporaryDirectory() as work:
        os.chdir(work)
        torch.set_num_threads(4)
        with whisper.model.disable_sdpa():
            export.main()
        ASSETS.mkdir(parents=True, exist_ok=True)
        for part in ("encoder.int8.onnx", "decoder.int8.onnx", "tokens.txt"):
            shutil.copy(f"{NAME}-{part}", ASSETS / f"{NAME}-{part}")


if __name__ == "__main__":
    main()
