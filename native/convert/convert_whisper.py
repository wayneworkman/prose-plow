#!/usr/bin/env python3
"""Converts an OpenAI Whisper encoder-decoder checkpoint directory to one GGUF file.

    convert_whisper.py [--llama-src DIR] --outtype {f32,f16} --outfile FILE [--name NAME] MODEL_DIR

MODEL_DIR holds config.json, generation_config.json, preprocessor_config.json, vocab.json,
added_tokens.json and model.safetensors. The GGUF writer comes from gguf-py inside the prepared
llama.cpp copy (--llama-src or PROSEPLOW_LLAMA_SRC), without modifying llama.cpp itself.

Shipping files are f16: 2D and 3D weight tensors are cast from IEEE float32 to IEEE float16
(round to nearest, ties to even), while 1D LayerNorm weights, biases and the 80x201 Mel filterbank
stay float32. f32 writes every tensor unchanged for validation against the reference checkpoint.

No code from the checkpoint directory is ever imported or executed. The output depends only on the
six input files and the command-line arguments.
"""
from __future__ import annotations

import argparse
import json
import logging
import os
import struct
import sys
import tempfile

from pathlib import Path


class WhisperConversionError(ValueError):
    """The checkpoint is not what this converter and native/speech agree on."""


def _require(condition: bool, message: str) -> None:
    if not condition:
        raise WhisperConversionError(message)


def _bytes_to_unicode_inverse() -> dict[str, int]:
    """Inverse of GPT-2's bytes_to_unicode table, mapping each token character back to its byte."""
    bs = (
        list(range(ord("!"), ord("~") + 1))
        + list(range(ord("\xa1"), ord("\xac") + 1))
        + list(range(ord("\xae"), ord("\xff") + 1))
    )
    cs = list(bs)
    extra = 0
    for b in range(256):
        if b not in bs:
            bs.append(b)
            cs.append(256 + extra)
            extra += 1
    return {chr(c): b for b, c in zip(bs, cs)}


def _read_safetensors(path: Path) -> dict[str, object]:
    import numpy as np

    with open(path, "rb") as fp:
        raw_len = fp.read(8)
        _require(len(raw_len) == 8, f"{path.name} is truncated")
        (header_len,) = struct.unpack("<Q", raw_len)
        header = json.loads(fp.read(header_len))
    data_offset = 8 + header_len
    file_size = path.stat().st_size
    mm = np.memmap(path, dtype=np.uint8, mode="r", offset=data_offset)
    tensors: dict[str, np.ndarray] = {}
    for name, info in header.items():
        if name == "__metadata__":
            continue
        _require(info.get("dtype") == "F32", f"{name} has dtype {info.get('dtype')!r}, expected 'F32'")
        begin, end = info["data_offsets"]
        _require(0 <= begin <= end <= file_size - data_offset, f"{name} data_offsets out of bounds")
        shape = tuple(int(d) for d in info["shape"])
        arr = mm[begin:end].view("<f4").reshape(shape)
        tensors[name] = arr
    return tensors


def _expected_tensor_names(enc_layers: int, dec_layers: int) -> list[str]:
    names = [
        "model.encoder.conv1.weight",
        "model.encoder.conv1.bias",
        "model.encoder.conv2.weight",
        "model.encoder.conv2.bias",
        "model.encoder.embed_positions.weight",
        "model.encoder.layer_norm.weight",
        "model.encoder.layer_norm.bias",
    ]
    for i in range(enc_layers):
        p = f"model.encoder.layers.{i}"
        names.extend([
            f"{p}.self_attn_layer_norm.weight",
            f"{p}.self_attn_layer_norm.bias",
            f"{p}.self_attn.q_proj.weight",
            f"{p}.self_attn.q_proj.bias",
            f"{p}.self_attn.k_proj.weight",
            f"{p}.self_attn.v_proj.weight",
            f"{p}.self_attn.v_proj.bias",
            f"{p}.self_attn.out_proj.weight",
            f"{p}.self_attn.out_proj.bias",
            f"{p}.final_layer_norm.weight",
            f"{p}.final_layer_norm.bias",
            f"{p}.fc1.weight",
            f"{p}.fc1.bias",
            f"{p}.fc2.weight",
            f"{p}.fc2.bias",
        ])
    names.extend([
        "model.decoder.embed_tokens.weight",
        "model.decoder.embed_positions.weight",
        "model.decoder.layer_norm.weight",
        "model.decoder.layer_norm.bias",
    ])
    for i in range(dec_layers):
        p = f"model.decoder.layers.{i}"
        names.extend([
            f"{p}.self_attn_layer_norm.weight",
            f"{p}.self_attn_layer_norm.bias",
            f"{p}.self_attn.q_proj.weight",
            f"{p}.self_attn.q_proj.bias",
            f"{p}.self_attn.k_proj.weight",
            f"{p}.self_attn.v_proj.weight",
            f"{p}.self_attn.v_proj.bias",
            f"{p}.self_attn.out_proj.weight",
            f"{p}.self_attn.out_proj.bias",
            f"{p}.encoder_attn_layer_norm.weight",
            f"{p}.encoder_attn_layer_norm.bias",
            f"{p}.encoder_attn.q_proj.weight",
            f"{p}.encoder_attn.q_proj.bias",
            f"{p}.encoder_attn.k_proj.weight",
            f"{p}.encoder_attn.v_proj.weight",
            f"{p}.encoder_attn.v_proj.bias",
            f"{p}.encoder_attn.out_proj.weight",
            f"{p}.encoder_attn.out_proj.bias",
            f"{p}.final_layer_norm.weight",
            f"{p}.final_layer_norm.bias",
            f"{p}.fc1.weight",
            f"{p}.fc1.bias",
            f"{p}.fc2.weight",
            f"{p}.fc2.bias",
        ])
    return names


def _build_token_table(model_dir: Path, vocab_size: int) -> tuple[int, list[int], bytes]:
    with open(model_dir / "vocab.json", encoding="utf-8") as fp:
        base_vocab: dict[str, int] = json.load(fp)
    with open(model_dir / "added_tokens.json", encoding="utf-8") as fp:
        added_vocab: dict[str, int] = json.load(fp)

    first_special = len(base_vocab)
    _require(first_special > 0 and first_special <= vocab_size, "unexpected base vocab size")
    u2b = _bytes_to_unicode_inverse()

    by_id: dict[int, bytes] = {}
    for token_str, tid in base_vocab.items():
        _require(0 <= tid < first_special and tid not in by_id, f"invalid base token id {tid}")
        try:
            by_id[tid] = bytes(u2b[ch] for ch in token_str)
        except KeyError as exc:
            raise WhisperConversionError(f"token {tid} contains non-GPT2 byte char {exc}") from exc

    for token_str, tid in added_vocab.items():
        _require(first_special <= tid < vocab_size and tid not in by_id, f"invalid added token id {tid}")
        by_id[tid] = token_str.encode("utf-8")

    _require(len(by_id) == vocab_size, f"vocab covers {len(by_id)} tokens, config.json states {vocab_size}")

    offsets = [0]
    chunks: list[bytes] = []
    running = 0
    for tid in range(vocab_size):
        raw = by_id[tid]
        chunks.append(raw)
        running += len(raw)
        offsets.append(running)
    return first_special, offsets, b"".join(chunks)


def _write_gguf(model_dir: Path, outtype: str, outfile: Path, model_name: str | None) -> None:
    import numpy as np
    import gguf

    with open(model_dir / "config.json", encoding="utf-8") as fp:
        cfg = json.load(fp)
    with open(model_dir / "generation_config.json", encoding="utf-8") as fp:
        gen_cfg = json.load(fp)
    with open(model_dir / "preprocessor_config.json", encoding="utf-8") as fp:
        pre_cfg = json.load(fp)

    _require(cfg.get("model_type") == "whisper" and cfg.get("architectures") == ["WhisperForConditionalGeneration"],
             "config.json does not describe a WhisperForConditionalGeneration checkpoint")
    _require(cfg.get("activation_function") == "gelu", f"unsupported activation {cfg.get('activation_function')!r}")
    _require(cfg.get("scale_embedding", False) is False, "scale_embedding=True is not supported")

    d_model = int(cfg["d_model"])
    enc_layers = int(cfg["encoder_layers"])
    enc_heads = int(cfg["encoder_attention_heads"])
    enc_ffn = int(cfg["encoder_ffn_dim"])
    dec_layers = int(cfg["decoder_layers"])
    dec_heads = int(cfg["decoder_attention_heads"])
    dec_ffn = int(cfg["decoder_ffn_dim"])
    max_src_pos = int(cfg["max_source_positions"])
    max_tgt_pos = int(cfg["max_target_positions"])
    vocab_size = int(cfg["vocab_size"])
    n_mels = int(cfg["num_mel_bins"])

    sampling_rate = int(pre_cfg["sampling_rate"])
    n_fft = int(pre_cfg["n_fft"])
    hop_length = int(pre_cfg["hop_length"])
    n_samples = int(pre_cfg["n_samples"])
    nb_max_frames = int(pre_cfg["nb_max_frames"])
    mel_filters = np.asarray(pre_cfg["mel_filters"], dtype="<f4")
    if mel_filters.shape == (n_fft // 2 + 1, n_mels):
        mel_filters = np.ascontiguousarray(mel_filters.T, dtype="<f4")
    else:
        mel_filters = np.ascontiguousarray(mel_filters, dtype="<f4")
    _require(mel_filters.shape == (n_mels, n_fft // 2 + 1), f"unexpected mel_filters shape {mel_filters.shape}")

    decoder_start_id = int(gen_cfg.get("decoder_start_token_id", cfg["decoder_start_token_id"]))
    eos_id = int(gen_cfg.get("eos_token_id", cfg["eos_token_id"]))
    pad_id = int(gen_cfg.get("pad_token_id", cfg["pad_token_id"]))
    no_timestamps_id = int(gen_cfg["no_timestamps_token_id"])
    begin_suppress = [int(x) for x in gen_cfg.get("begin_suppress_tokens", cfg.get("begin_suppress_tokens", []))]
    suppress = [int(x) for x in gen_cfg.get("suppress_tokens", cfg.get("suppress_tokens", []))]

    first_special, token_offsets, token_bytes = _build_token_table(model_dir, vocab_size)
    tensors = _read_safetensors(model_dir / "model.safetensors")
    expected_names = _expected_tensor_names(enc_layers, dec_layers)
    _require(set(tensors.keys()) == set(expected_names),
             f"tensor set mismatch: missing {sorted(set(expected_names) - set(tensors.keys()))[:4]}, "
             f"unexpected {sorted(set(tensors.keys()) - set(expected_names))[:4]}")

    writer = gguf.GGUFWriter(path=None, arch="whisper", use_temp_file=False)
    writer.add_name(model_name or "whisper-base.en")
    writer.add_file_type(gguf.LlamaFileType.ALL_F32 if outtype == "f32" else gguf.LlamaFileType.MOSTLY_F16)

    writer.add_uint32("whisper.d_model", d_model)
    writer.add_uint32("whisper.encoder_layers", enc_layers)
    writer.add_uint32("whisper.encoder_attention_heads", enc_heads)
    writer.add_uint32("whisper.encoder_ffn_dim", enc_ffn)
    writer.add_uint32("whisper.decoder_layers", dec_layers)
    writer.add_uint32("whisper.decoder_attention_heads", dec_heads)
    writer.add_uint32("whisper.decoder_ffn_dim", dec_ffn)
    writer.add_uint32("whisper.max_source_positions", max_src_pos)
    writer.add_uint32("whisper.max_target_positions", max_tgt_pos)
    writer.add_uint32("whisper.vocab_size", vocab_size)
    writer.add_uint32("whisper.num_mel_bins", n_mels)
    writer.add_uint32("whisper.sampling_rate", sampling_rate)
    writer.add_uint32("whisper.n_fft", n_fft)
    writer.add_uint32("whisper.hop_length", hop_length)
    writer.add_uint32("whisper.n_samples", n_samples)
    writer.add_uint32("whisper.nb_max_frames", nb_max_frames)
    writer.add_float32("whisper.layernorm_eps", 1e-5)
    writer.add_uint32("whisper.decoder_start_token_id", decoder_start_id)
    writer.add_uint32("whisper.eos_token_id", eos_id)
    writer.add_uint32("whisper.pad_token_id", pad_id)
    writer.add_uint32("whisper.no_timestamps_token_id", no_timestamps_id)
    writer.add_uint32("whisper.first_special_token_id", first_special)
    writer.add_key_value("whisper.begin_suppress_tokens", begin_suppress, gguf.GGUFValueType.ARRAY, gguf.GGUFValueType.INT32)
    writer.add_key_value("whisper.suppress_tokens", suppress, gguf.GGUFValueType.ARRAY, gguf.GGUFValueType.INT32)
    writer.add_key_value("whisper.token_offsets", token_offsets, gguf.GGUFValueType.ARRAY, gguf.GGUFValueType.UINT32)
    writer.add_key_value("whisper.token_bytes", list(token_bytes), gguf.GGUFValueType.ARRAY, gguf.GGUFValueType.UINT8)

    writer.add_tensor("mel_filters", mel_filters)
    for name in expected_names:
        arr = np.ascontiguousarray(tensors[name], dtype="<f4")
        if outtype == "f16" and arr.ndim >= 2:
            out_arr = arr.astype("<f2")
            _require(bool(np.isfinite(out_arr).all()), f"{name} overflowed in float16")
        else:
            out_arr = arr
        writer.add_tensor(name, out_arr)

    writer.write_header_to_file(path=outfile)
    writer.write_kv_data_to_file()
    writer.write_tensors_to_file(progress=False)
    writer.close()


def main() -> int:
    parser = argparse.ArgumentParser(description="Convert an OpenAI Whisper checkpoint to GGUF")
    parser.add_argument("model", type=Path, help="directory with config.json, model.safetensors and tokenizer files")
    parser.add_argument("--llama-src", type=Path, default=os.environ.get("PROSEPLOW_LLAMA_SRC"),
                        help="the prepared llama.cpp copy (default: $PROSEPLOW_LLAMA_SRC)")
    parser.add_argument("--outtype", choices=("f32", "f16"), required=True)
    parser.add_argument("--outfile", type=Path, required=True)
    parser.add_argument("--name", default=None, help="general.name of the result (default: whisper-base.en)")
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()

    if args.llama_src is None:
        parser.error("no prepared llama.cpp copy: pass --llama-src or set PROSEPLOW_LLAMA_SRC")
    llama_src = Path(args.llama_src).resolve()
    if not (llama_src / ".proseplow-prepared").is_file():
        parser.error(f"{llama_src} is not a prepared copy (run native/tools/prepare-llama-src.sh)")
    if not args.model.is_dir():
        parser.error(f"{args.model} is not a directory")

    model_dir = args.model.resolve()
    for entry in list(sys.path):
        if Path(entry or os.getcwd()).resolve() == model_dir:
            sys.path.remove(entry)

    sys.dont_write_bytecode = True
    os.environ.pop("NO_LOCAL_GGUF", None)
    os.environ.setdefault("TQDM_DISABLE", "1")
    os.environ["HF_HUB_OFFLINE"] = "1"
    os.environ["TRANSFORMERS_OFFLINE"] = "1"
    sys.path.insert(0, str(llama_src / "gguf-py"))

    logging.basicConfig(level=logging.DEBUG if args.verbose else logging.WARNING)

    out = args.outfile.resolve()
    out.parent.mkdir(parents=True, exist_ok=True)
    handle, partial_name = tempfile.mkstemp(prefix=f".{out.name}.", suffix=".partial", dir=out.parent)
    os.close(handle)
    partial = Path(partial_name)
    try:
        _write_gguf(model_dir, args.outtype, partial, args.name)
        umask = os.umask(0)
        os.umask(umask)
        os.chmod(partial, 0o666 & ~umask)
        os.replace(partial, out)
    except WhisperConversionError as exc:
        print(f"convert_whisper: {model_dir}: {exc}", file=sys.stderr)
        return 1
    finally:
        partial.unlink(missing_ok=True)

    print(f"convert_whisper: wrote {out} ({out.stat().st_size} bytes, {args.outtype})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
