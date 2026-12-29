#!/usr/bin/env python3
"""Converts the Silero VAD ONNX checkpoint directory to one 16 kHz GGUF file.

    convert_silero_vad.py [--llama-src DIR] --outtype {f32,f16} --outfile FILE [--name NAME] MODEL_DIR

MODEL_DIR holds onnx/model.onnx. The ONNX protobuf wire format is parsed directly without
importing code from the checkpoint or requiring an ONNX runtime: only the 16 kHz branch's float32
weight initializers are extracted and verified by shape and name.

Shipping files are f16: multi-channel encoder convolutions and LSTM matrices are cast from IEEE
float32 to IEEE float16 (round to nearest, ties to even), while the STFT basis, the 1x1 decoder
head and 1D biases remain float32. f32 writes every tensor unchanged for validation against the
reference ONNX graph.
"""
from __future__ import annotations

import argparse
import logging
import os
import struct
import sys
import tempfile

from pathlib import Path


class SileroVadConversionError(ValueError):
    """The checkpoint does not match the expected 16 kHz Silero VAD ONNX graph."""


def _require(condition: bool, message: str) -> None:
    if not condition:
        raise SileroVadConversionError(message)


def _read_varint(buf: bytes, pos: int) -> tuple[int, int]:
    result = 0
    shift = 0
    n = len(buf)
    while pos < n:
        byte = buf[pos]
        pos += 1
        result |= (byte & 0x7F) << shift
        if not (byte & 0x80):
            return result, pos
        shift += 7
        _require(shift <= 70, "malformed protobuf varint")
    raise SileroVadConversionError("truncated protobuf varint")


def _parse_fields(buf: bytes) -> list[tuple[int, int, object]]:
    pos = 0
    end = len(buf)
    fields: list[tuple[int, int, object]] = []
    while pos < end:
        tag, pos = _read_varint(buf, pos)
        field_num = tag >> 3
        wire_type = tag & 7
        if wire_type == 0:
            val, pos = _read_varint(buf, pos)
            fields.append((field_num, wire_type, val))
        elif wire_type == 1:
            _require(pos + 8 <= end, "truncated fixed64 field")
            fields.append((field_num, wire_type, buf[pos:pos + 8]))
            pos += 8
        elif wire_type == 2:
            length, pos = _read_varint(buf, pos)
            _require(pos + length <= end, "truncated length-delimited field")
            fields.append((field_num, wire_type, buf[pos:pos + length]))
            pos += length
        elif wire_type == 5:
            _require(pos + 4 <= end, "truncated fixed32 field")
            fields.append((field_num, wire_type, buf[pos:pos + 4]))
            pos += 4
        else:
            raise SileroVadConversionError(f"unsupported protobuf wire type {wire_type}")
    return fields


def _parse_tensor_proto(buf: bytes):
    import numpy as np

    dims: list[int] = []
    dtype: int | None = None
    name = ""
    raw_data: bytes | None = None
    float_data: list[float] = []
    int64_data: list[int] = []
    for fn, wt, val in _parse_fields(buf):
        if fn == 1 and wt == 0:
            dims.append(int(val))
        elif fn == 1 and wt == 2:
            sub = bytes(val)
            p = 0
            while p < len(sub):
                d, p = _read_varint(sub, p)
                dims.append(int(d))
        elif fn == 2 and wt == 0:
            dtype = int(val)
        elif fn == 4 and wt == 2:
            raw = bytes(val)
            float_data.extend(struct.unpack("<" + "f" * (len(raw) // 4), raw))
        elif fn == 4 and wt == 5:
            float_data.append(struct.unpack("<f", bytes(val))[0])
        elif fn == 7 and wt == 0:
            v = int(val)
            int64_data.append(v if v < (1 << 63) else v - (1 << 64))
        elif fn == 7 and wt == 2:
            sub = bytes(val)
            p = 0
            while p < len(sub):
                v, p = _read_varint(sub, p)
                int64_data.append(v if v < (1 << 63) else v - (1 << 64))
        elif fn == 8 and wt == 2:
            name = bytes(val).decode("utf-8")
        elif fn == 9 and wt == 2:
            raw_data = bytes(val)

    if dtype == 1:  # FLOAT
        if raw_data is not None:
            arr = np.frombuffer(raw_data, dtype="<f4").copy()
        else:
            arr = np.asarray(float_data, dtype="<f4")
    elif dtype == 7:  # INT64
        if raw_data is not None:
            arr = np.frombuffer(raw_data, dtype="<i8").copy()
        else:
            arr = np.asarray(int64_data, dtype="<i8")
    else:
        return name, None
    if dims:
        arr = arr.reshape(tuple(dims))
    return name, arr


def extract_16khz_tensors(onnx_path: Path) -> dict[str, object]:
    """Extracts and verifies the 16 kHz branch weights from onnx/model.onnx."""
    raw = onnx_path.read_bytes()
    graph_blobs = [bytes(v) for fn, wt, v in _parse_fields(raw) if fn == 7 and wt == 2]
    _require(len(graph_blobs) == 1, "expected exactly one top-level GraphProto in model.onnx")

    sr_const = None
    then_graph: bytes | None = None
    for fn, wt, val in _parse_fields(graph_blobs[0]):
        if fn == 5 and wt == 2:
            tname, tarr = _parse_tensor_proto(bytes(val))
            if tname == "Constant_0_output" and tarr is not None and tarr.size == 1:
                sr_const = int(tarr.reshape(-1)[0])
            continue
        if fn != 1 or wt != 2:
            continue
        op_type = ""
        attrs: dict[str, bytes] = {}
        for nfn, nwt, nval in _parse_fields(bytes(val)):
            if nfn == 4 and nwt == 2:
                op_type = bytes(nval).decode("utf-8")
            elif nfn == 5 and nwt == 2:
                attr_name = ""
                attr_payload: bytes | None = None
                for afn, awt, aval in _parse_fields(bytes(nval)):
                    if afn == 1 and awt == 2:
                        attr_name = bytes(aval).decode("utf-8")
                    elif afn in (5, 6) and awt == 2:
                        attr_payload = bytes(aval)
                if attr_name and attr_payload is not None:
                    attrs[attr_name] = attr_payload
        if op_type == "Constant" and "value" in attrs:
            _, arr = _parse_tensor_proto(attrs["value"])
            if arr is not None and arr.size == 1:
                sr_const = int(arr.reshape(-1)[0])
        elif op_type == "If" and "then_branch" in attrs:
            then_graph = attrs["then_branch"]

    _require(sr_const == 16000, f"expected top-level sample-rate check for 16000 Hz, got {sr_const}")
    _require(then_graph is not None, "missing 16 kHz then_branch in model.onnx")

    prefix = "If_0_then_branch__Inline_0__"
    inits: dict[str, object] = {}
    for fn, wt, val in _parse_fields(then_graph):
        if fn == 5 and wt == 2:
            tname, tarr = _parse_tensor_proto(bytes(val))
            if tarr is not None:
                short = tname[len(prefix):] if tname.startswith(prefix) else tname
                inits[short] = tarr

    mapping = {
        "stft.basis": ("stft.forward_basis_buffer", (258, 1, 256)),
        "enc.0.weight": ("encoder.0.reparam_conv.weight", (128, 129, 3)),
        "enc.0.bias": ("encoder.0.reparam_conv.bias", (128,)),
        "enc.1.weight": ("encoder.1.reparam_conv.weight", (64, 128, 3)),
        "enc.1.bias": ("encoder.1.reparam_conv.bias", (64,)),
        "enc.2.weight": ("encoder.2.reparam_conv.weight", (64, 64, 3)),
        "enc.2.bias": ("encoder.2.reparam_conv.bias", (64,)),
        "enc.3.weight": ("encoder.3.reparam_conv.weight", (128, 64, 3)),
        "enc.3.bias": ("encoder.3.reparam_conv.bias", (128,)),
        "lstm.weight_ih": ("/Unsqueeze_7_output_0_subg_96_sub_graph2", (1, 512, 128)),
        "lstm.weight_hh": ("/Unsqueeze_8_output_0_subg_96_sub_graph2", (1, 512, 128)),
        "lstm.bias": ("/Unsqueeze_9_output_0_subg_96_sub_graph2", (1, 1024)),
        "dec.weight": ("decoder.decoder.2.weight", (1, 128, 1)),
        "dec.bias": ("decoder.decoder.2.bias", (1,)),
    }

    import numpy as np

    extracted: dict[str, np.ndarray] = {}
    for gguf_name, (src_name, expected_shape) in mapping.items():
        _require(src_name in inits, f"missing initializer {src_name!r} in 16 kHz branch")
        arr = np.ascontiguousarray(inits[src_name], dtype="<f4")
        _require(arr.shape == expected_shape, f"{src_name} has shape {arr.shape}, expected {expected_shape}")
        if gguf_name in ("lstm.weight_ih", "lstm.weight_hh"):
            arr = arr.reshape(512, 128)
        elif gguf_name == "lstm.bias":
            arr = arr.reshape(1024)
        extracted[gguf_name] = arr
    return extracted


def _stays_f32(name: str) -> bool:
    return name in ("stft.basis", "dec.weight", "lstm.bias") or name.endswith(".bias")


def _write_gguf(model_dir: Path, outtype: str, outfile: Path, model_name: str | None) -> None:
    import numpy as np
    import gguf

    onnx_path = model_dir / "onnx" / "model.onnx"
    _require(onnx_path.is_file(), f"missing {onnx_path}")
    tensors = extract_16khz_tensors(onnx_path)

    writer = gguf.GGUFWriter(path=None, arch="silero_vad", use_temp_file=False)
    writer.add_name(model_name or "silero-vad")
    writer.add_file_type(gguf.LlamaFileType.ALL_F32 if outtype == "f32" else gguf.LlamaFileType.MOSTLY_F16)

    writer.add_uint32("silero_vad.sampling_rate", 16000)
    writer.add_uint32("silero_vad.window_samples", 512)
    writer.add_uint32("silero_vad.context_samples", 64)
    writer.add_uint32("silero_vad.reflect_pad", 64)
    writer.add_uint32("silero_vad.n_fft", 256)
    writer.add_uint32("silero_vad.hop_length", 128)
    writer.add_uint32("silero_vad.hidden_size", 128)
    writer.add_string("silero_vad.lstm_gate_order", "iofc")

    order = [
        "stft.basis",
        "enc.0.weight", "enc.0.bias",
        "enc.1.weight", "enc.1.bias",
        "enc.2.weight", "enc.2.bias",
        "enc.3.weight", "enc.3.bias",
        "lstm.weight_ih", "lstm.weight_hh", "lstm.bias",
        "dec.weight", "dec.bias",
    ]
    for name in order:
        arr = tensors[name]
        if outtype == "f16" and not _stays_f32(name):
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
    parser = argparse.ArgumentParser(description="Convert a Silero VAD ONNX checkpoint to 16 kHz GGUF")
    parser.add_argument("model", type=Path, help="directory containing onnx/model.onnx")
    parser.add_argument("--llama-src", type=Path, default=os.environ.get("PROSEPLOW_LLAMA_SRC"),
                        help="the prepared llama.cpp copy (default: $PROSEPLOW_LLAMA_SRC)")
    parser.add_argument("--outtype", choices=("f32", "f16"), required=True)
    parser.add_argument("--outfile", type=Path, required=True)
    parser.add_argument("--name", default=None, help="general.name of the result (default: silero-vad)")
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
    except SileroVadConversionError as exc:
        print(f"convert_silero_vad: {model_dir}: {exc}", file=sys.stderr)
        return 1
    finally:
        partial.unlink(missing_ok=True)

    print(f"convert_silero_vad: wrote {out} ({out.stat().st_size} bytes, {args.outtype})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
