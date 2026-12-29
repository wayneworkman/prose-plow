#!/usr/bin/env python3
"""Converts a Kokoro-82M TTS checkpoint and Misaki US-English G2P lexicon to one GGUF file.

    convert_kokoro.py [--llama-src DIR] --extra-source lexicon=DIR --outtype {f32,f16} --outfile FILE [--name NAME] MODEL_DIR

MODEL_DIR holds config.json, kokoro-v1_0.pth and voices/af_heart.pt from hexgrad/Kokoro-82M.
The lexicon extra source holds us_gold.json and us_silver.json from datasets/hexgrad/misaki.
Both PyTorch files are loaded strictly with torch.load(..., map_location="cpu", weights_only=True),
and no code from either input directory is ever imported or executed.

WeightNorm (weight_g, weight_v) pairs are folded in float64 to IEEE float32 weights at conversion
time, the unused ALBERT pooler is omitted, and ConvTranspose1d upsampler weights in the ISTFTNet
generator are transposed from (in_ch, out_ch, kernel) to (kernel, out_ch, in_ch) for direct GEMM
evaluation. In f16 mode, 2D and 3D weight tensors with at least 1,024 elements (excluding 1D Snake
alpha vectors) are cast to IEEE float16; biases, norms, Snake alphas, small 1D/depthwise kernels
and the 510x256 af_heart style matrix remain float32. The US-English word-to-phoneme lexicon is
packed deterministically into two read-only tensors (kokoro.lexicon.offsets and kokoro.lexicon.blob)
so runtime lookup maps straight out of the GGUF file without heap copies.
"""
from __future__ import annotations

import argparse
import json
import logging
import os
import sys
import tempfile

from pathlib import Path


class KokoroConversionError(ValueError):
    """The checkpoint or lexicon is not what this converter and native/speech agree on."""


def _require(condition: bool, message: str) -> None:
    if not condition:
        raise KokoroConversionError(message)


# All-caps entries in us_gold.json with {'NOUN': None} that are natural spoken interjections or
# words rather than letter-by-letter initialisms in mixed-case English prose.
_SPOKEN_ALL_CAPS = frozenset({
    "AH", "ETC", "HI", "HM", "HMM", "ISO", "MM", "OH", "OK", "WHO",
})


def _expected_folded_shapes() -> dict[str, tuple[int, ...]]:
    shapes: dict[str, tuple[int, ...]] = {
        "bert.embeddings.word_embeddings.weight": (178, 128),
        "bert.embeddings.position_embeddings.weight": (512, 128),
        "bert.embeddings.token_type_embeddings.weight": (2, 128),
        "bert.embeddings.LayerNorm.weight": (128,),
        "bert.embeddings.LayerNorm.bias": (128,),
        "bert.encoder.embedding_hidden_mapping_in.weight": (768, 128),
        "bert.encoder.embedding_hidden_mapping_in.bias": (768,),
        "bert.layer.attention.query.weight": (768, 768),
        "bert.layer.attention.query.bias": (768,),
        "bert.layer.attention.key.weight": (768, 768),
        "bert.layer.attention.key.bias": (768,),
        "bert.layer.attention.value.weight": (768, 768),
        "bert.layer.attention.value.bias": (768,),
        "bert.layer.attention.dense.weight": (768, 768),
        "bert.layer.attention.dense.bias": (768,),
        "bert.layer.attention.LayerNorm.weight": (768,),
        "bert.layer.attention.LayerNorm.bias": (768,),
        "bert.layer.ffn.weight": (2048, 768),
        "bert.layer.ffn.bias": (2048,),
        "bert.layer.ffn_output.weight": (768, 2048),
        "bert.layer.ffn_output.bias": (768,),
        "bert.layer.full_layer_layer_norm.weight": (768,),
        "bert.layer.full_layer_layer_norm.bias": (768,),
        "bert_encoder.weight": (512, 768),
        "bert_encoder.bias": (512,),
        "text_encoder.embedding.weight": (178, 512),
    }

    for i in range(3):
        shapes[f"text_encoder.cnn.{i}.0.weight"] = (512, 512, 5)
        shapes[f"text_encoder.cnn.{i}.0.bias"] = (512,)
        shapes[f"text_encoder.cnn.{i}.1.gamma"] = (512,)
        shapes[f"text_encoder.cnn.{i}.1.beta"] = (512,)

    def add_bilstm(prefix: str, input_dim: int, hidden_dim: int = 256) -> None:
        g = 4 * hidden_dim
        shapes[f"{prefix}.weight_ih_l0"] = (g, input_dim)
        shapes[f"{prefix}.weight_hh_l0"] = (g, hidden_dim)
        shapes[f"{prefix}.bias_ih_l0"] = (g,)
        shapes[f"{prefix}.bias_hh_l0"] = (g,)
        shapes[f"{prefix}.weight_ih_l0_reverse"] = (g, input_dim)
        shapes[f"{prefix}.weight_hh_l0_reverse"] = (g, hidden_dim)
        shapes[f"{prefix}.bias_ih_l0_reverse"] = (g,)
        shapes[f"{prefix}.bias_hh_l0_reverse"] = (g,)

    add_bilstm("text_encoder.lstm", 512)

    for i in (0, 2, 4):
        add_bilstm(f"predictor.text_encoder.lstms.{i}", 640)
    for i in (1, 3, 5):
        shapes[f"predictor.text_encoder.lstms.{i}.fc.weight"] = (1024, 128)
        shapes[f"predictor.text_encoder.lstms.{i}.fc.bias"] = (1024,)

    add_bilstm("predictor.lstm", 640)
    shapes["predictor.duration_proj.linear_layer.weight"] = (50, 512)
    shapes["predictor.duration_proj.linear_layer.bias"] = (50,)
    add_bilstm("predictor.shared", 640)

    def add_adain_resblk1d(prefix: str, dim_in: int, dim_out: int, upsample: bool = False) -> None:
        shapes[f"{prefix}.conv1.weight"] = (dim_out, dim_in, 3)
        shapes[f"{prefix}.conv1.bias"] = (dim_out,)
        shapes[f"{prefix}.conv2.weight"] = (dim_out, dim_out, 3)
        shapes[f"{prefix}.conv2.bias"] = (dim_out,)
        shapes[f"{prefix}.norm1.fc.weight"] = (2 * dim_in, 128)
        shapes[f"{prefix}.norm1.fc.bias"] = (2 * dim_in,)
        shapes[f"{prefix}.norm2.fc.weight"] = (2 * dim_out, 128)
        shapes[f"{prefix}.norm2.fc.bias"] = (2 * dim_out,)
        if dim_in != dim_out:
            shapes[f"{prefix}.conv1x1.weight"] = (dim_out, dim_in, 1)
        if upsample:
            shapes[f"{prefix}.pool.weight"] = (dim_in, 1, 3)
            shapes[f"{prefix}.pool.bias"] = (dim_in,)

    for branch in ("F0", "N"):
        add_adain_resblk1d(f"predictor.{branch}.0", 512, 512, upsample=False)
        add_adain_resblk1d(f"predictor.{branch}.1", 512, 256, upsample=True)
        add_adain_resblk1d(f"predictor.{branch}.2", 256, 256, upsample=False)
        shapes[f"predictor.{branch}_proj.weight"] = (1, 256, 1)
        shapes[f"predictor.{branch}_proj.bias"] = (1,)

    shapes["decoder.F0_conv.weight"] = (1, 1, 3)
    shapes["decoder.F0_conv.bias"] = (1,)
    shapes["decoder.N_conv.weight"] = (1, 1, 3)
    shapes["decoder.N_conv.bias"] = (1,)
    shapes["decoder.asr_res.0.weight"] = (64, 512, 1)
    shapes["decoder.asr_res.0.bias"] = (64,)
    add_adain_resblk1d("decoder.encode", 514, 1024, upsample=False)
    for i in range(3):
        add_adain_resblk1d(f"decoder.decode.{i}", 1090, 1024, upsample=False)
    add_adain_resblk1d("decoder.decode.3", 1090, 512, upsample=True)

    shapes["decoder.generator.m_source.l_linear.weight"] = (1, 9)
    shapes["decoder.generator.m_source.l_linear.bias"] = (1,)
    # Transposed from PyTorch (in_ch, out_ch, k) to (k, out_ch, in_ch) for direct GEMM evaluation.
    shapes["decoder.generator.ups.0.weight"] = (20, 256, 512)
    shapes["decoder.generator.ups.0.bias"] = (256,)
    shapes["decoder.generator.ups.1.weight"] = (12, 128, 256)
    shapes["decoder.generator.ups.1.bias"] = (128,)
    shapes["decoder.generator.noise_convs.0.weight"] = (256, 22, 12)
    shapes["decoder.generator.noise_convs.0.bias"] = (256,)
    shapes["decoder.generator.noise_convs.1.weight"] = (128, 22, 1)
    shapes["decoder.generator.noise_convs.1.bias"] = (128,)

    def add_istft_resblock(prefix: str, channels: int, kernel_size: int) -> None:
        for j in range(3):
            shapes[f"{prefix}.convs1.{j}.weight"] = (channels, channels, kernel_size)
            shapes[f"{prefix}.convs1.{j}.bias"] = (channels,)
            shapes[f"{prefix}.convs2.{j}.weight"] = (channels, channels, kernel_size)
            shapes[f"{prefix}.convs2.{j}.bias"] = (channels,)
            shapes[f"{prefix}.adain1.{j}.fc.weight"] = (2 * channels, 128)
            shapes[f"{prefix}.adain1.{j}.fc.bias"] = (2 * channels,)
            shapes[f"{prefix}.adain2.{j}.fc.weight"] = (2 * channels, 128)
            shapes[f"{prefix}.adain2.{j}.fc.bias"] = (2 * channels,)
            shapes[f"{prefix}.alpha1.{j}"] = (channels,)
            shapes[f"{prefix}.alpha2.{j}"] = (channels,)

    add_istft_resblock("decoder.generator.noise_res.0", 256, 7)
    add_istft_resblock("decoder.generator.noise_res.1", 128, 11)
    for idx, ksz in enumerate((3, 7, 11)):
        add_istft_resblock(f"decoder.generator.resblocks.{idx}", 256, ksz)
    for idx, ksz in enumerate((3, 7, 11)):
        add_istft_resblock(f"decoder.generator.resblocks.{3 + idx}", 128, ksz)

    shapes["decoder.generator.conv_post.weight"] = (22, 128, 7)
    shapes["decoder.generator.conv_post.bias"] = (22,)
    return shapes


def _encode_phonemes(ps: str, vocab: dict[str, int]) -> bytes:
    # Kokoro v1.0 phoneme mapping (misaki en.py): flap U+027E -> 'T', glottal stop U+0294 -> 't'.
    mapped = ps.replace("\u027e", "T").replace("\u0294", "t")
    try:
        ids = bytes(vocab[ch] for ch in mapped)
    except KeyError as exc:
        raise KokoroConversionError(f"lexicon phoneme {exc} is not in Kokoro config.json vocab") from exc
    _require(0 < len(ids) <= 255, f"invalid encoded phoneme length {len(ids)} for {ps!r}")
    return ids


def _build_lexicon_tables(lexicon_dir: Path, vocab: dict[str, int]) -> tuple[object, object]:
    import numpy as np

    with open(lexicon_dir / "us_gold.json", encoding="utf-8") as fp:
        gold: dict[str, object] = json.load(fp)
    with open(lexicon_dir / "us_silver.json", encoding="utf-8") as fp:
        silver: dict[str, object] = json.load(fp)

    _require(isinstance(gold, dict) and len(gold) > 50_000, "us_gold.json is unexpectedly small")
    _require(isinstance(silver, dict) and len(silver) > 50_000, "us_silver.json is unexpectedly small")

    # Parse every entry into (is_gold, noun_is_acronym, default_ids, verb_ids, noun_ids, past_ids, adj_ids).
    parsed: dict[str, tuple[bool, bool, bytes, bytes | None, bytes | None, bytes | None, bytes | None]] = {}

    for is_gold, source in ((False, silver), (True, gold)):
        for raw_key, raw_val in source.items():
            if not isinstance(raw_key, str) or not raw_key:
                continue
            key_bytes = raw_key.encode("utf-8")
            if len(key_bytes) > 255:
                continue

            noun_is_acronym = False
            verb_ids: bytes | None = None
            noun_ids: bytes | None = None
            past_ids: bytes | None = None
            adj_ids: bytes | None = None

            if isinstance(raw_val, str):
                if not raw_val:
                    continue
                def_ids = _encode_phonemes(raw_val, vocab)
            elif isinstance(raw_val, dict):
                def_str = raw_val.get("DEFAULT")
                if not isinstance(def_str, str) or not def_str:
                    continue
                def_ids = _encode_phonemes(def_str, vocab)
                if "NOUN" in raw_val and raw_val["NOUN"] is None:
                    if raw_key == raw_key.upper() and raw_key.isalpha() and raw_key not in _SPOKEN_ALL_CAPS:
                        noun_is_acronym = True
                elif isinstance(raw_val.get("NOUN"), str) and raw_val["NOUN"]:
                    cand = _encode_phonemes(raw_val["NOUN"], vocab)
                    if cand != def_ids:
                        noun_ids = cand

                if isinstance(raw_val.get("VERB"), str) and raw_val["VERB"]:
                    cand = _encode_phonemes(raw_val["VERB"], vocab)
                    if cand != def_ids:
                        verb_ids = cand

                past_str = raw_val.get("VBN") or raw_val.get("VBD")
                if isinstance(past_str, str) and past_str:
                    cand = _encode_phonemes(past_str, vocab)
                    if cand != def_ids:
                        past_ids = cand

                if isinstance(raw_val.get("ADJ"), str) and raw_val["ADJ"]:
                    cand = _encode_phonemes(raw_val["ADJ"], vocab)
                    if cand != def_ids:
                        adj_ids = cand
            else:
                continue

            parsed[raw_key] = (is_gold, noun_is_acronym, def_ids, verb_ids, noun_ids, past_ids, adj_ids)

    # Ensure every capitalised-only word also has a lowercase entry when lowercase is absent,
    # matching Misaki's grow_dictionary fallback without duplicating lowercase entries as TitleCase.
    lower_fill: dict[str, tuple[bool, bool, bytes, bytes | None, bytes | None, bytes | None, bytes | None]] = {}
    for key in sorted(parsed.keys()):
        if len(key) >= 2:
            kl = key.lower()
            if key == kl.capitalize() and kl not in parsed and kl not in lower_fill:
                lower_fill[kl] = parsed[key]
    parsed.update(lower_fill)

    # Omit non-lowercase keys whose payload is identical to their lowercase entry and have no acronym flag.
    compact: list[tuple[bytes, bytes]] = []
    for key, rec in parsed.items():
        kl = key.lower()
        if key != kl and len(key) >= 2 and not rec[1]:
            low_rec = parsed.get(kl)
            if low_rec is not None and low_rec[2:] == rec[2:] and (low_rec[0] or not rec[0]):
                continue
        is_gold, noun_is_acronym, def_ids, verb_ids, noun_ids, past_ids, adj_ids = rec
        flags = 0
        if is_gold:
            flags |= 0x01
        if noun_is_acronym:
            flags |= 0x02
        if verb_ids is not None:
            flags |= 0x04
        if noun_ids is not None:
            flags |= 0x08
        if past_ids is not None:
            flags |= 0x10
        if adj_ids is not None:
            flags |= 0x20

        kb = key.encode("utf-8")
        parts = [bytes([len(kb)]), kb, bytes([flags, len(def_ids)]), def_ids]
        for opt in (verb_ids, noun_ids, past_ids, adj_ids):
            if opt is not None:
                parts.append(bytes([len(opt)]))
                parts.append(opt)
        compact.append((kb, b"".join(parts)))

    compact.sort(key=lambda item: item[0])
    offsets = np.empty(len(compact), dtype="<i4")
    chunks: list[bytes] = []
    cursor = 0
    for idx, (_, payload) in enumerate(compact):
        offsets[idx] = cursor
        chunks.append(payload)
        cursor += len(payload)
    blob_bytes = b"".join(chunks)
    _require(cursor == len(blob_bytes) and cursor < (1 << 30), "lexicon blob size out of range")
    blob = np.frombuffer(blob_bytes, dtype=np.int8).copy()
    return offsets, blob


def _load_and_fold_weights(model_dir: Path) -> dict[str, object]:
    import numpy as np
    import torch

    ckpt = torch.load(model_dir / "kokoro-v1_0.pth", map_location="cpu", weights_only=True)
    _require(isinstance(ckpt, dict), "kokoro-v1_0.pth did not load as a state dictionary group")
    expected_groups = {"bert", "bert_encoder", "predictor", "text_encoder", "decoder"}
    _require(set(ckpt.keys()) == expected_groups, f"unexpected top-level groups {sorted(ckpt.keys())}")

    folded: dict[str, np.ndarray] = {}
    omitted = {"bert.pooler.weight", "bert.pooler.bias"}

    for group in sorted(ckpt.keys()):
        raw_sd = ckpt[group]
        _require(isinstance(raw_sd, dict), f"group {group!r} is not a dict")
        clean_sd: dict[str, torch.Tensor] = {}
        for k, v in raw_sd.items():
            _require(isinstance(v, torch.Tensor), f"{group}.{k} is not a Tensor")
            ck = k[7:] if k.startswith("module.") else k
            clean_sd[ck] = v.detach().cpu()

        consumed: set[str] = set()
        for ck in sorted(clean_sd.keys()):
            if ck in consumed:
                continue
            full_key = f"{group}.{ck}"
            if full_key in omitted:
                consumed.add(ck)
                continue

            if ck.endswith(".weight_g"):
                prefix = ck[:-9]
                v_key = f"{prefix}.weight_v"
                _require(v_key in clean_sd, f"missing {group}.{v_key} for WeightNorm pair")
                consumed.add(ck)
                consumed.add(v_key)
                g = clean_sd[ck].to(torch.float64)
                v = clean_sd[v_key].to(torch.float64)
                dims = tuple(range(1, v.ndim))
                norm = torch.linalg.vector_norm(v, dim=dims, keepdim=True)
                _require(bool(torch.all(norm > 0)), f"zero WeightNorm vector in {group}.{prefix}")
                t = (g * (v / norm)).to(torch.float32)
                out_name = f"{group}.{prefix}.weight"
            elif ck.endswith(".weight_v"):
                raise KokoroConversionError(f"orphan weight_v tensor {full_key}")
            else:
                consumed.add(ck)
                t = clean_sd[ck].to(torch.float32)
                out_name = full_key

            if out_name.startswith("bert.encoder.albert_layer_groups.0.albert_layers.0."):
                out_name = "bert.layer." + out_name[len("bert.encoder.albert_layer_groups.0.albert_layers.0."):]
            _require(len(out_name) < 64, f"GGUF tensor name {out_name!r} exceeds GGML_MAX_NAME (64)")

            if ".alpha1." in out_name or ".alpha2." in out_name:
                _require(t.ndim == 3 and t.shape[0] == 1 and t.shape[2] == 1, f"unexpected Snake alpha shape {t.shape}")
                t = t.reshape(t.shape[1])
            elif out_name in ("decoder.generator.ups.0.weight", "decoder.generator.ups.1.weight"):
                _require(t.ndim == 3, f"unexpected upsampler shape {t.shape} on {out_name}")
                t = t.permute(2, 1, 0).contiguous()

            arr = np.ascontiguousarray(t.numpy(), dtype="<f4")
            _require(bool(np.isfinite(arr).all()), f"non-finite values in {out_name}")
            folded[out_name] = arr

    expected = _expected_folded_shapes()
    _require(
        set(folded.keys()) == set(expected.keys()),
        f"folded tensor set mismatch: missing {sorted(set(expected) - set(folded))[:5]}, "
        f"unexpected {sorted(set(folded) - set(expected))[:5]}",
    )
    for name, exp_shape in expected.items():
        actual_shape = tuple(folded[name].shape)
        _require(actual_shape == exp_shape, f"{name} has shape {actual_shape}, expected {exp_shape}")
    return folded


def _write_gguf(model_dir: Path, lexicon_dir: Path, outtype: str, outfile: Path, model_name: str | None) -> None:
    import numpy as np
    import torch
    import gguf

    with open(model_dir / "config.json", encoding="utf-8") as fp:
        cfg = json.load(fp)

    plbert = cfg.get("plbert", {})
    istft = cfg.get("istftnet", {})
    _require(int(cfg.get("n_token", 0)) == 178, "unexpected n_token in Kokoro config.json")
    _require(int(cfg.get("hidden_dim", 0)) == 512, "unexpected hidden_dim in Kokoro config.json")
    _require(int(cfg.get("style_dim", 0)) == 128, "unexpected style_dim in Kokoro config.json")
    _require(int(cfg.get("n_layer", 0)) == 3, "unexpected n_layer in Kokoro config.json")
    _require(int(cfg.get("max_dur", 0)) == 50, "unexpected max_dur in Kokoro config.json")
    _require(int(cfg.get("text_encoder_kernel_size", 0)) == 5, "unexpected text_encoder_kernel_size")
    _require(int(plbert.get("hidden_size", 0)) == 768, "unexpected plbert.hidden_size")
    _require(int(plbert.get("num_attention_heads", 0)) == 12, "unexpected plbert.num_attention_heads")
    _require(int(plbert.get("intermediate_size", 0)) == 2048, "unexpected plbert.intermediate_size")
    _require(int(plbert.get("max_position_embeddings", 0)) == 512, "unexpected plbert.max_position_embeddings")
    _require(int(plbert.get("num_hidden_layers", 0)) == 12, "unexpected plbert.num_hidden_layers")
    _require(istft.get("upsample_rates") == [10, 6], "unexpected istftnet.upsample_rates")
    _require(istft.get("upsample_kernel_sizes") == [20, 12], "unexpected istftnet.upsample_kernel_sizes")
    _require(int(istft.get("gen_istft_n_fft", 0)) == 20, "unexpected istftnet.gen_istft_n_fft")
    _require(int(istft.get("gen_istft_hop_size", 0)) == 5, "unexpected istftnet.gen_istft_hop_size")
    _require(istft.get("resblock_kernel_sizes") == [3, 7, 11], "unexpected istftnet.resblock_kernel_sizes")

    vocab_raw: dict[str, int] = cfg.get("vocab", {})
    _require(isinstance(vocab_raw, dict) and len(vocab_raw) == 114, "unexpected Kokoro phoneme vocab table")
    vocab_pairs: list[tuple[int, int]] = []
    for ch, tid in vocab_raw.items():
        _require(isinstance(ch, str) and len(ch) == 1, f"multi-codepoint vocab symbol {ch!r}")
        _require(isinstance(tid, int) and 0 < tid < 178, f"out-of-range token id {tid}")
        vocab_pairs.append((ord(ch), tid))
    vocab_pairs.sort(key=lambda item: item[0])
    vocab_codepoints = [cp for cp, _ in vocab_pairs]
    vocab_ids = [tid for _, tid in vocab_pairs]

    voice_raw = torch.load(model_dir / "voices" / "af_heart.pt", map_location="cpu", weights_only=True)
    _require(isinstance(voice_raw, torch.Tensor) and tuple(voice_raw.shape) == (510, 1, 256),
             f"unexpected af_heart.pt shape {getattr(voice_raw, 'shape', None)}")
    voice_arr = np.ascontiguousarray(voice_raw.detach().cpu().to(torch.float32).reshape(510, 256).numpy(), dtype="<f4")
    _require(bool(np.isfinite(voice_arr).all()), "non-finite values in af_heart.pt")

    lex_offsets, lex_blob = _build_lexicon_tables(lexicon_dir, vocab_raw)
    folded = _load_and_fold_weights(model_dir)

    writer = gguf.GGUFWriter(path=None, arch="kokoro", use_temp_file=False)
    writer.add_name(model_name or "kokoro-82m")
    writer.add_file_type(gguf.LlamaFileType.ALL_F32 if outtype == "f32" else gguf.LlamaFileType.MOSTLY_F16)

    writer.add_uint32("kokoro.sampling_rate", 24000)
    writer.add_uint32("kokoro.samples_per_frame", 600)
    writer.add_uint32("kokoro.n_token", 178)
    writer.add_uint32("kokoro.max_phonemes", 510)
    writer.add_uint32("kokoro.context_length", 512)
    writer.add_uint32("kokoro.hidden_dim", 512)
    writer.add_uint32("kokoro.style_dim", 128)
    writer.add_uint32("kokoro.n_layer", 3)
    writer.add_uint32("kokoro.max_dur", 50)
    writer.add_uint32("kokoro.bert_embedding_size", 128)
    writer.add_uint32("kokoro.bert_hidden_size", 768)
    writer.add_uint32("kokoro.bert_heads", 12)
    writer.add_uint32("kokoro.bert_intermediate_size", 2048)
    writer.add_uint32("kokoro.bert_layers", 12)
    writer.add_float32("kokoro.bert_ln_eps", 1e-12)
    writer.add_float32("kokoro.norm_eps", 1e-5)
    writer.add_uint32("kokoro.istft_n_fft", 20)
    writer.add_uint32("kokoro.istft_hop", 5)
    writer.add_string("kokoro.default_voice", "af_heart")
    writer.add_uint32("kokoro.lexicon_entries", int(lex_offsets.shape[0]))
    writer.add_key_value("kokoro.vocab_codepoints", vocab_codepoints, gguf.GGUFValueType.ARRAY, gguf.GGUFValueType.UINT32)
    writer.add_key_value("kokoro.vocab_ids", vocab_ids, gguf.GGUFValueType.ARRAY, gguf.GGUFValueType.UINT32)

    writer.add_tensor("voice.af_heart", voice_arr)
    writer.add_tensor("kokoro.lexicon.offsets", lex_offsets)
    writer.add_tensor("kokoro.lexicon.blob", lex_blob)

    for name in sorted(folded.keys()):
        arr = folded[name]
        if outtype == "f16" and arr.ndim >= 2 and arr.size >= 1024:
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
    parser = argparse.ArgumentParser(description="Convert a Kokoro-82M TTS checkpoint and Misaki lexicon to GGUF")
    parser.add_argument("model", type=Path, help="directory with config.json, kokoro-v1_0.pth and voices/af_heart.pt")
    parser.add_argument("--llama-src", type=Path, default=os.environ.get("PROSEPLOW_LLAMA_SRC"),
                        help="the prepared llama.cpp copy (default: $PROSEPLOW_LLAMA_SRC)")
    parser.add_argument("--extra-source", action="append", default=[], metavar="ROLE=DIR",
                        help="extra verified input directory (expects lexicon=DIR with us_gold.json and us_silver.json)")
    parser.add_argument("--outtype", choices=("f32", "f16"), required=True)
    parser.add_argument("--outfile", type=Path, required=True)
    parser.add_argument("--name", default=None, help="general.name of the result (default: kokoro-82m)")
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args()

    if args.llama_src is None:
        parser.error("no prepared llama.cpp copy: pass --llama-src or set PROSEPLOW_LLAMA_SRC")
    llama_src = Path(args.llama_src).resolve()
    if not (llama_src / ".proseplow-prepared").is_file():
        parser.error(f"{llama_src} is not a prepared copy (run native/tools/prepare-llama-src.sh)")
    if not args.model.is_dir():
        parser.error(f"{args.model} is not a directory")

    extra_map: dict[str, Path] = {}
    for item in args.extra_source:
        role, sep, raw_dir = item.partition("=")
        if not sep or not role or not raw_dir:
            parser.error(f"invalid --extra-source {item!r}, expected ROLE=DIR")
        extra_path = Path(raw_dir).resolve()
        if not extra_path.is_dir():
            parser.error(f"extra source {role!r} directory {extra_path} does not exist")
        extra_map[role] = extra_path
    if "lexicon" not in extra_map:
        parser.error("missing required --extra-source lexicon=DIR")

    model_dir = args.model.resolve()
    lexicon_dir = extra_map["lexicon"]
    for entry in list(sys.path):
        resolved = Path(entry or os.getcwd()).resolve()
        if resolved in (model_dir, lexicon_dir):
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
        _write_gguf(model_dir, lexicon_dir, args.outtype, partial, args.name)
        umask = os.umask(0)
        os.umask(umask)
        os.chmod(partial, 0o666 & ~umask)
        os.replace(partial, out)
    except KokoroConversionError as exc:
        print(f"convert_kokoro: {model_dir}: {exc}", file=sys.stderr)
        return 1
    finally:
        partial.unlink(missing_ok=True)

    print(f"convert_kokoro: wrote {out} ({out.stat().st_size} bytes, {args.outtype})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
