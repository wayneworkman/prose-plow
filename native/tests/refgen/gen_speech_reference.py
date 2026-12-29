#!/usr/bin/env python3
"""Generates reference binary vectors for Silero VAD, Whisper base.en and Kokoro-82M host tests.

    gen_speech_reference.py --kind {silero-vad,whisper,kokoro} --model-dir DIR --out FILE

Evaluates the pinned checkpoint directly in float32 PyTorch and writes a compact binary file that
test_silero_vad, test_whisper and test_kokoro_tts compare against both F32 and F16 GGUF builds.
"""
from __future__ import annotations

import argparse
import json
import math
import os
import struct
import sys
import wave

from pathlib import Path

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

REPO = Path(__file__).resolve().parent.parent.parent.parent
sys.path.insert(0, str(REPO / "native" / "convert"))


def _synthetic_formant_clip(seed: int, duration_s: float = 2.4) -> np.ndarray:
    """Deterministic voiced formant syllables separated by silence pauses at 16 kHz."""
    sr = 16000
    n = int(duration_s * sr)
    t = np.arange(n, dtype=np.float64) / sr
    rng = np.random.default_rng(seed)

    # Fundamental pitch contour around 135 Hz + harmonics shaped by moving vowel formants.
    f0 = 132.0 + 18.0 * np.sin(2.0 * np.pi * 1.7 * t)
    phase = 2.0 * np.pi * np.cumsum(f0) / sr
    glot = np.zeros_like(t)
    for h in range(1, 22):
        f_h = h * f0
        # Formant peaks moving between (500, 1500, 2500) Hz and (320, 2100, 2800) Hz.
        f1 = 420.0 + 140.0 * np.sin(2.0 * np.pi * 2.3 * t)
        f2 = 1750.0 + 420.0 * np.cos(2.0 * np.pi * 1.9 * t)
        f3 = 2650.0 + 200.0 * np.sin(2.0 * np.pi * 3.1 * t)
        env = (
            np.exp(-0.5 * ((f_h - f1) / 90.0) ** 2)
            + 0.7 * np.exp(-0.5 * ((f_h - f2) / 140.0) ** 2)
            + 0.35 * np.exp(-0.5 * ((f_h - f3) / 180.0) ** 2)
        ) / (h ** 0.55)
        glot += env * np.sin(h * phase + float(rng.uniform(0.0, 2.0 * np.pi)))

    # Syllable envelope: 0.35 s silence, 0.75 s speech, 0.25 s pause, 0.70 s speech, trailing silence.
    gate = np.zeros_like(t)
    for a, b in ((0.35, 1.10), (1.35, 2.05)):
        idx = (t >= a) & (t < b)
        local = (t[idx] - a) / (b - a)
        gate[idx] = np.sin(np.pi * np.clip(local * 8.0, 0.0, 0.5)) * np.sin(np.pi * np.clip((1.0 - local) * 8.0, 0.0, 0.5))

    fricative = rng.normal(0.0, 0.025, size=n) * ((t >= 0.32) & (t < 0.38)).astype(np.float64)
    sig = glot * gate
    peak = max(float(np.abs(sig).max()), 1e-6)
    sig = 0.55 * (sig / peak) + fricative
    return np.clip(sig, -0.98, 0.98).astype("<f4")


def _optional_spoken_clip() -> tuple[str, np.ndarray] | None:
    """Loads a local uncompressed 48 kHz / 16 kHz mono WAV prompt when available on the host."""
    candidate = Path("/usr/share/sounds/alsa/Front_Center.wav")
    if not candidate.is_file():
        return None
    try:
        with wave.open(str(candidate), "rb") as wf:
            if wf.getnchannels() != 1 or wf.getsampwidth() != 2 or wf.getframerate() not in (16000, 48000):
                return None
            raw = wf.readframes(wf.getnframes())
            rate = wf.getframerate()
    except OSError:
        return None
    pcm = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
    if rate == 48000:
        # Simple 7-tap low-pass anti-alias filter before 3:1 decimation to 16 kHz.
        kernel = np.array([0.05, 0.12, 0.20, 0.26, 0.20, 0.12, 0.05], dtype=np.float32)
        filtered = np.convolve(pcm, kernel, mode="same")
        pcm = np.ascontiguousarray(filtered[::3], dtype="<f4")
    return "spoken_prompt", pcm


def _write_silero_reference(model_dir: Path, out_path: Path) -> None:
    import convert_silero_vad as conv

    tensors = conv.extract_16khz_tensors(model_dir / "onnx" / "model.onnx")

    spoken = _optional_spoken_clip()
    core = spoken[1] if spoken is not None else _synthetic_formant_clip(seed=17, duration_s=2.2)
    waveform = np.concatenate([
        np.zeros(512 * 10, dtype="<f4"),
        core,
        np.zeros(512 * 12, dtype="<f4"),
        _synthetic_formant_clip(seed=29, duration_s=1.6),
        np.zeros(512 * 10, dtype="<f4"),
    ])
    n_frames = len(waveform) // 512
    waveform = np.ascontiguousarray(waveform[:n_frames * 512], dtype="<f4")

    with torch.inference_mode():
        basis = torch.from_numpy(tensors["stft.basis"])
        c0w, c0b = torch.from_numpy(tensors["enc.0.weight"]), torch.from_numpy(tensors["enc.0.bias"])
        c1w, c1b = torch.from_numpy(tensors["enc.1.weight"]), torch.from_numpy(tensors["enc.1.bias"])
        c2w, c2b = torch.from_numpy(tensors["enc.2.weight"]), torch.from_numpy(tensors["enc.2.bias"])
        c3w, c3b = torch.from_numpy(tensors["enc.3.weight"]), torch.from_numpy(tensors["enc.3.bias"])
        w_ih = torch.from_numpy(tensors["lstm.weight_ih"])
        w_hh = torch.from_numpy(tensors["lstm.weight_hh"])
        bias = torch.from_numpy(tensors["lstm.bias"])
        dec_w, dec_b = torch.from_numpy(tensors["dec.weight"]), torch.from_numpy(tensors["dec.bias"])

        h = torch.zeros(1, 128, dtype=torch.float32)
        c = torch.zeros(1, 128, dtype=torch.float32)
        ctx = torch.zeros(1, 64, dtype=torch.float32)
        probs = np.zeros(n_frames, dtype="<f4")

        for idx in range(n_frames):
            frame = torch.from_numpy(waveform[idx * 512:(idx + 1) * 512]).unsqueeze(0)
            x = torch.cat([ctx, frame], dim=1)
            ctx = frame[:, -64:]
            xp = F.pad(x.unsqueeze(1), (0, 64), mode="reflect")
            stft = F.conv1d(xp, basis, stride=128)
            mag = torch.sqrt(stft[:, :129, :] ** 2 + stft[:, 129:, :] ** 2)
            y = F.relu(F.conv1d(mag, c0w, c0b, stride=1, padding=1))
            y = F.relu(F.conv1d(y, c1w, c1b, stride=2, padding=1))
            y = F.relu(F.conv1d(y, c2w, c2b, stride=2, padding=1))
            y = F.relu(F.conv1d(y, c3w, c3b, stride=1, padding=1)).squeeze(-1)
            gates = y @ w_ih.T + h @ w_hh.T + bias[:512] + bias[512:]
            gi, go, gf, gc = gates.chunk(4, dim=-1)
            c = torch.sigmoid(gf) * c + torch.sigmoid(gi) * torch.tanh(gc)
            h = torch.sigmoid(go) * torch.tanh(c)
            out = F.conv1d(F.relu(h).unsqueeze(-1), dec_w, dec_b)
            probs[idx] = float(torch.sigmoid(out).mean().item())

    out_path.parent.mkdir(parents=True, exist_ok=True)
    with open(out_path, "wb") as fp:
        fp.write(b"PVAD1\x00\x00\x00")
        fp.write(struct.pack("<II", n_frames, int(spoken is not None)))
        fp.write(waveform.tobytes())
        fp.write(probs.tobytes())


def _write_whisper_reference(model_dir: Path, out_path: Path) -> None:
    os.environ["HF_HUB_OFFLINE"] = "1"
    os.environ["TRANSFORMERS_OFFLINE"] = "1"
    from transformers import WhisperForConditionalGeneration, WhisperProcessor

    proc = WhisperProcessor.from_pretrained(str(model_dir), local_files_only=True)
    model = WhisperForConditionalGeneration.from_pretrained(str(model_dir), local_files_only=True).eval()

    with open(model_dir / "config.json", encoding="utf-8") as fp:
        cfg = json.load(fp)
    with open(model_dir / "generation_config.json", encoding="utf-8") as fp:
        gen_cfg = json.load(fp)

    vocab_size = int(cfg["vocab_size"])
    start_id = int(gen_cfg.get("decoder_start_token_id", cfg["decoder_start_token_id"]))
    eos_id = int(gen_cfg.get("eos_token_id", cfg["eos_token_id"]))
    no_ts_id = int(gen_cfg["no_timestamps_token_id"])
    suppress = set(int(x) for x in gen_cfg.get("suppress_tokens", cfg.get("suppress_tokens", [])))
    begin_suppress = set(int(x) for x in gen_cfg.get("begin_suppress_tokens", cfg.get("begin_suppress_tokens", [])))

    cases: list[tuple[str, np.ndarray, int]] = []
    spoken = _optional_spoken_clip()
    if spoken is not None:
        cases.append((spoken[0], spoken[1], 1))
    cases.append(("synthetic_a", _synthetic_formant_clip(seed=101, duration_s=2.0), 0))

    out_path.parent.mkdir(parents=True, exist_ok=True)
    with torch.inference_mode(), open(out_path, "wb") as fp:
        fp.write(b"PWSP1\x00\x00\x00")
        fp.write(struct.pack("<II", len(cases), vocab_size))

        for label, pcm, is_spoken in cases:
            feats = proc(pcm, sampling_rate=16000, return_tensors="pt").input_features
            enc_out = model.model.encoder(feats).last_hidden_state

            seq = [start_id, no_ts_id]
            first_logits: np.ndarray | None = None
            emitted: list[int] = []
            for step in range(64):
                dec_in = torch.tensor([seq], dtype=torch.long)
                dec_h = model.model.decoder(input_ids=dec_in, encoder_hidden_states=enc_out).last_hidden_state
                raw_logits = (dec_h[0, -1] @ model.model.decoder.embed_tokens.weight.T).clone()
                if step == 0:
                    first_logits = raw_logits.numpy().astype("<f4", copy=True)
                for sid in suppress:
                    raw_logits[sid] = -float("inf")
                if step == 0:
                    for sid in begin_suppress:
                        raw_logits[sid] = -float("inf")
                for tid in range(no_ts_id, vocab_size):
                    if tid != eos_id:
                        raw_logits[tid] = -float("inf")
                nxt = int(torch.argmax(raw_logits).item())
                if nxt == eos_id:
                    break
                emitted.append(nxt)
                seq.append(nxt)

            assert first_logits is not None
            text = proc.tokenizer.decode(emitted, skip_special_tokens=True, clean_up_tokenization_spaces=False).strip()
            label_bytes = label.encode("utf-8")
            text_bytes = text.encode("utf-8")
            tokens_arr = np.asarray(emitted, dtype="<i4")

            fp.write(struct.pack("<IIIII", len(label_bytes), is_spoken, len(pcm), len(emitted), len(text_bytes)))
            fp.write(label_bytes)
            fp.write(np.ascontiguousarray(pcm, dtype="<f4").tobytes())
            fp.write(first_logits.tobytes())
            fp.write(tokens_arr.tobytes())
            fp.write(text_bytes)


def _write_kokoro_reference(model_dir: Path, out_path: Path) -> None:
    os.environ["HF_HUB_OFFLINE"] = "1"
    os.environ["TRANSFORMERS_OFFLINE"] = "1"
    from torch.nn.utils.parametrizations import weight_norm
    from transformers import AlbertConfig, AlbertModel

    class KokoroPrng:
        def __init__(self, seed: int = 0x4B4F4B4F524F3832) -> None:
            self.state = (seed if seed else 0x4B4F4B4F524F3832) & 0xFFFFFFFFFFFFFFFF

        def next_u64(self) -> int:
            self.state = (self.state + 0x9E3779B97F4A7C15) & 0xFFFFFFFFFFFFFFFF
            z = self.state
            z = ((z ^ (z >> 30)) * 0xBF58476D1CE4E5B9) & 0xFFFFFFFFFFFFFFFF
            z = ((z ^ (z >> 27)) * 0x94D049BB133111EB) & 0xFFFFFFFFFFFFFFFF
            return (z ^ (z >> 31)) & 0xFFFFFFFFFFFFFFFF

        def next_uniform_open(self) -> float:
            return ((self.next_u64() >> 11) + 0.5) * (1.0 / 9007199254740992.0)

        def randn_tensor(self, shape: tuple[int, ...]) -> torch.Tensor:
            n = math.prod(shape)
            out = [0.0] * n
            i = 0
            two_pi = 6.28318530717958647692
            while i < n:
                u1 = self.next_uniform_open()
                u2 = self.next_uniform_open()
                r = math.sqrt(-2.0 * math.log(u1))
                th = two_pi * u2
                out[i] = r * math.cos(th)
                i += 1
                if i < n:
                    out[i] = r * math.sin(th)
                    i += 1
            return torch.tensor(out, dtype=torch.float32).reshape(shape)

    class ChannelLayerNorm(nn.Module):
        def __init__(self, channels: int, eps: float = 1e-5) -> None:
            super().__init__()
            self.channels = channels
            self.eps = eps
            self.gamma = nn.Parameter(torch.ones(channels))
            self.beta = nn.Parameter(torch.zeros(channels))

        def forward(self, x: torch.Tensor) -> torch.Tensor:
            return F.layer_norm(x.transpose(1, -1), (self.channels,), self.gamma, self.beta, self.eps).transpose(1, -1)

    class AdaLayerNorm(nn.Module):
        def __init__(self, style_dim: int, channels: int, eps: float = 1e-5) -> None:
            super().__init__()
            self.channels = channels
            self.eps = eps
            self.fc = nn.Linear(style_dim, channels * 2)

        def forward(self, x: torch.Tensor, s: torch.Tensor) -> torch.Tensor:
            gamma, beta = self.fc(s).chunk(2, dim=-1)
            normed = F.layer_norm(x, (self.channels,), eps=self.eps)
            return (1.0 + gamma.unsqueeze(1)) * normed + beta.unsqueeze(1)

    class AdaIN1d(nn.Module):
        def __init__(self, style_dim: int, num_features: int) -> None:
            super().__init__()
            self.norm = nn.InstanceNorm1d(num_features, affine=True)
            self.fc = nn.Linear(style_dim, num_features * 2)

        def forward(self, x: torch.Tensor, s: torch.Tensor) -> torch.Tensor:
            gamma, beta = self.fc(s).unsqueeze(-1).chunk(2, dim=1)
            return (1.0 + gamma) * self.norm(x) + beta

    class AdainResBlk1d(nn.Module):
        def __init__(self, dim_in: int, dim_out: int, style_dim: int, upsample: bool = False) -> None:
            super().__init__()
            self.upsample = upsample
            self.learned_sc = dim_in != dim_out
            self.conv1 = weight_norm(nn.Conv1d(dim_in, dim_out, 3, 1, 1))
            self.conv2 = weight_norm(nn.Conv1d(dim_out, dim_out, 3, 1, 1))
            self.norm1 = AdaIN1d(style_dim, dim_in)
            self.norm2 = AdaIN1d(style_dim, dim_out)
            if self.learned_sc:
                self.conv1x1 = weight_norm(nn.Conv1d(dim_in, dim_out, 1, 1, 0, bias=False))
            if upsample:
                self.pool = weight_norm(nn.ConvTranspose1d(dim_in, dim_in, 3, stride=2, padding=1, output_padding=1, groups=dim_in))

        def forward(self, x: torch.Tensor, s: torch.Tensor) -> torch.Tensor:
            sc = F.interpolate(x, scale_factor=2, mode="nearest") if self.upsample else x
            if self.learned_sc:
                sc = self.conv1x1(sc)
            r = F.leaky_relu(self.norm1(x, s), 0.2)
            if self.upsample:
                r = self.pool(r)
            r = self.conv1(r)
            r = F.leaky_relu(self.norm2(r, s), 0.2)
            r = self.conv2(r)
            return (r + sc) * (2.0 ** -0.5)

    class AdaINResBlock1(nn.Module):
        def __init__(self, channels: int, kernel_size: int, dilations: tuple[int, int, int], style_dim: int) -> None:
            super().__init__()
            self.convs1 = nn.ModuleList([
                weight_norm(nn.Conv1d(channels, channels, kernel_size, 1, dilation=d, padding=(kernel_size * d - d) // 2))
                for d in dilations
            ])
            self.convs2 = nn.ModuleList([
                weight_norm(nn.Conv1d(channels, channels, kernel_size, 1, dilation=1, padding=(kernel_size - 1) // 2))
                for _ in dilations
            ])
            self.adain1 = nn.ModuleList([AdaIN1d(style_dim, channels) for _ in dilations])
            self.adain2 = nn.ModuleList([AdaIN1d(style_dim, channels) for _ in dilations])
            self.alpha1 = nn.ParameterList([nn.Parameter(torch.ones(1, channels, 1)) for _ in dilations])
            self.alpha2 = nn.ParameterList([nn.Parameter(torch.ones(1, channels, 1)) for _ in dilations])

        def forward(self, x: torch.Tensor, s: torch.Tensor) -> torch.Tensor:
            for c1, c2, n1, n2, a1, a2 in zip(self.convs1, self.convs2, self.adain1, self.adain2, self.alpha1, self.alpha2):
                xt = n1(x, s)
                xt = xt + (1.0 / a1) * (torch.sin(a1 * xt) ** 2)
                xt = c1(xt)
                xt = n2(xt, s)
                xt = xt + (1.0 / a2) * (torch.sin(a2 * xt) ** 2)
                xt = c2(xt)
                x = xt + x
            return x

    class DurationEncoder(nn.Module):
        def __init__(self, sty_dim: int, d_model: int, nlayers: int) -> None:
            super().__init__()
            self.lstms = nn.ModuleList()
            for _ in range(nlayers):
                self.lstms.append(nn.LSTM(d_model + sty_dim, d_model // 2, 1, batch_first=True, bidirectional=True))
                self.lstms.append(AdaLayerNorm(sty_dim, d_model))

        def forward(self, d_en: torch.Tensor, style: torch.Tensor) -> torch.Tensor:
            # d_en: (1, 512, T), style: (1, 128)
            T = d_en.shape[-1]
            s_exp = style.unsqueeze(1).expand(1, T, -1)
            x = torch.cat([d_en.transpose(1, 2), s_exp], dim=-1)  # (1, T, 640)
            for block in self.lstms:
                if isinstance(block, AdaLayerNorm):
                    x = block(x, style)
                    x = torch.cat([x, s_exp], dim=-1)
                else:
                    x, _ = block(x)
            return x

    class LinearNormWrap(nn.Module):
        def __init__(self, in_dim: int, out_dim: int) -> None:
            super().__init__()
            self.linear_layer = nn.Linear(in_dim, out_dim)

        def forward(self, x: torch.Tensor) -> torch.Tensor:
            return self.linear_layer(x)

    class ProsodyPredictor(nn.Module):
        def __init__(self, style_dim: int, d_hid: int, nlayers: int, max_dur: int) -> None:
            super().__init__()
            self.text_encoder = DurationEncoder(style_dim, d_hid, nlayers)
            self.lstm = nn.LSTM(d_hid + style_dim, d_hid // 2, 1, batch_first=True, bidirectional=True)
            self.duration_proj = LinearNormWrap(d_hid, max_dur)
            self.shared = nn.LSTM(d_hid + style_dim, d_hid // 2, 1, batch_first=True, bidirectional=True)
            self.F0 = nn.ModuleList([
                AdainResBlk1d(d_hid, d_hid, style_dim, upsample=False),
                AdainResBlk1d(d_hid, d_hid // 2, style_dim, upsample=True),
                AdainResBlk1d(d_hid // 2, d_hid // 2, style_dim, upsample=False),
            ])
            self.N = nn.ModuleList([
                AdainResBlk1d(d_hid, d_hid, style_dim, upsample=False),
                AdainResBlk1d(d_hid, d_hid // 2, style_dim, upsample=True),
                AdainResBlk1d(d_hid // 2, d_hid // 2, style_dim, upsample=False),
            ])
            self.F0_proj = nn.Conv1d(d_hid // 2, 1, 1)
            self.N_proj = nn.Conv1d(d_hid // 2, 1, 1)

    class TextEncoder(nn.Module):
        def __init__(self, channels: int, kernel_size: int, depth: int, n_symbols: int) -> None:
            super().__init__()
            self.embedding = nn.Embedding(n_symbols, channels)
            pad = (kernel_size - 1) // 2
            self.cnn = nn.ModuleList([
                nn.Sequential(
                    weight_norm(nn.Conv1d(channels, channels, kernel_size=kernel_size, padding=pad)),
                    ChannelLayerNorm(channels),
                    nn.LeakyReLU(0.2),
                )
                for _ in range(depth)
            ])
            self.lstm = nn.LSTM(channels, channels // 2, 1, batch_first=True, bidirectional=True)

        def forward(self, ids: torch.Tensor) -> torch.Tensor:
            x = self.embedding(ids).transpose(1, 2)
            for c in self.cnn:
                x = c(x)
            x, _ = self.lstm(x.transpose(1, 2))
            return x.transpose(1, 2)

    class SourceModuleDet(nn.Module):
        def __init__(self) -> None:
            super().__init__()
            self.l_linear = nn.Linear(9, 1)

        def forward(self, f0_up: torch.Tensor, seed: int) -> torch.Tensor:
            # f0_up: (1, L_audio, 1)
            rng = KokoroPrng(seed)
            fn = f0_up * torch.arange(1, 10, dtype=torch.float32).view(1, 1, 9)
            rad = (fn / 24000.0) % 1.0
            rand_ini = torch.tensor(
                [[0.0] + [rng.next_uniform_open() for _ in range(8)]],
                dtype=torch.float32,
            )
            rad[:, 0, :] = rad[:, 0, :] + rand_ini
            rad_lr = F.interpolate(rad.to(torch.float64).transpose(1, 2), scale_factor=1.0 / 300.0, mode="linear").transpose(1, 2)
            phase = torch.cumsum(rad_lr, dim=1) * (2.0 * math.pi)
            phase_hr = F.interpolate(phase.transpose(1, 2) * 300.0, scale_factor=300.0, mode="linear").transpose(1, 2)
            sines = torch.sin(phase_hr).to(torch.float32) * 0.1
            uv = (f0_up > 10.0).to(torch.float32)
            noise_amp = uv * 0.003 + (1.0 - uv) * (0.1 / 3.0)
            noise = noise_amp * rng.randn_tensor(tuple(sines.shape))
            sine_wavs = sines * uv + noise
            return torch.tanh(self.l_linear(sine_wavs))

    class GeneratorDet(nn.Module):
        def __init__(self, style_dim: int) -> None:
            super().__init__()
            self.m_source = SourceModuleDet()
            self.ups = nn.ModuleList([
                weight_norm(nn.ConvTranspose1d(512, 256, 20, 10, padding=5)),
                weight_norm(nn.ConvTranspose1d(256, 128, 12, 6, padding=3)),
            ])
            self.noise_convs = nn.ModuleList([
                nn.Conv1d(22, 256, kernel_size=12, stride=6, padding=3),
                nn.Conv1d(22, 128, kernel_size=1),
            ])
            self.noise_res = nn.ModuleList([
                AdaINResBlock1(256, 7, (1, 3, 5), style_dim),
                AdaINResBlock1(128, 11, (1, 3, 5), style_dim),
            ])
            self.resblocks = nn.ModuleList([
                AdaINResBlock1(256, 3, (1, 3, 5), style_dim),
                AdaINResBlock1(256, 7, (1, 3, 5), style_dim),
                AdaINResBlock1(256, 11, (1, 3, 5), style_dim),
                AdaINResBlock1(128, 3, (1, 3, 5), style_dim),
                AdaINResBlock1(128, 7, (1, 3, 5), style_dim),
                AdaINResBlock1(128, 11, (1, 3, 5), style_dim),
            ])
            self.conv_post = weight_norm(nn.Conv1d(128, 22, 7, 1, padding=3))
            self.reflection_pad = nn.ReflectionPad1d((1, 0))
            self.window = torch.hann_window(20, periodic=True, dtype=torch.float32)

        def forward(self, x: torch.Tensor, s: torch.Tensor, f0: torch.Tensor, seed: int) -> torch.Tensor:
            f0_up = F.interpolate(f0.unsqueeze(1), scale_factor=300, mode="nearest").transpose(1, 2)
            har_src = self.m_source(f0_up, seed).transpose(1, 2).squeeze(1)
            stft_c = torch.stft(har_src, 20, 5, 20, window=self.window, return_complex=True)
            har = torch.cat([torch.abs(stft_c), torch.angle(stft_c)], dim=1)
            for i in range(2):
                x = F.leaky_relu(x, negative_slope=0.1)
                x_src = self.noise_res[i](self.noise_convs[i](har), s)
                x = self.ups[i](x)
                if i == 1:
                    x = self.reflection_pad(x)
                x = x + x_src
                x = (self.resblocks[3 * i](x, s) + self.resblocks[3 * i + 1](x, s) + self.resblocks[3 * i + 2](x, s)) / 3.0
            x = F.leaky_relu(x)
            x = self.conv_post(x)
            spec = torch.exp(x[:, :11, :])
            phase = torch.sin(x[:, 11:, :])
            audio = torch.istft(spec * torch.exp(phase * 1j), 20, 5, 20, window=self.window)
            return audio.squeeze(0)

    class DecoderDet(nn.Module):
        def __init__(self, dim_in: int, style_dim: int) -> None:
            super().__init__()
            self.encode = AdainResBlk1d(dim_in + 2, 1024, style_dim)
            self.decode = nn.ModuleList([
                AdainResBlk1d(1090, 1024, style_dim),
                AdainResBlk1d(1090, 1024, style_dim),
                AdainResBlk1d(1090, 1024, style_dim),
                AdainResBlk1d(1090, 512, style_dim, upsample=True),
            ])
            self.F0_conv = weight_norm(nn.Conv1d(1, 1, kernel_size=3, stride=2, padding=1))
            self.N_conv = weight_norm(nn.Conv1d(1, 1, kernel_size=3, stride=2, padding=1))
            self.asr_res = nn.Sequential(weight_norm(nn.Conv1d(512, 64, kernel_size=1)))
            self.generator = GeneratorDet(style_dim)

        def forward(self, asr: torch.Tensor, f0: torch.Tensor, n: torch.Tensor, s: torch.Tensor, seed: int) -> torch.Tensor:
            f0_ds = self.F0_conv(f0.unsqueeze(1))
            n_ds = self.N_conv(n.unsqueeze(1))
            x = self.encode(torch.cat([asr, f0_ds, n_ds], dim=1), s)
            asr_r = self.asr_res(asr)
            for idx, blk in enumerate(self.decode):
                x = torch.cat([x, asr_r, f0_ds, n_ds], dim=1)
                x = blk(x, s)
            return self.generator(x, s, f0, seed)

    with open(model_dir / "config.json", encoding="utf-8") as fp:
        cfg = json.load(fp)
    vocab: dict[str, int] = cfg["vocab"]

    bert = AlbertModel(AlbertConfig(vocab_size=cfg["n_token"], **cfg["plbert"])).eval()
    bert_encoder = nn.Linear(cfg["plbert"]["hidden_size"], cfg["hidden_dim"]).eval()
    predictor = ProsodyPredictor(cfg["style_dim"], cfg["hidden_dim"], cfg["n_layer"], cfg["max_dur"]).eval()
    text_encoder = TextEncoder(cfg["hidden_dim"], cfg["text_encoder_kernel_size"], cfg["n_layer"], cfg["n_token"]).eval()
    decoder = DecoderDet(cfg["hidden_dim"], cfg["style_dim"]).eval()

    ckpt = torch.load(model_dir / "kokoro-v1_0.pth", map_location="cpu", weights_only=True)
    modules = {
        "bert": bert,
        "bert_encoder": bert_encoder,
        "predictor": predictor,
        "text_encoder": text_encoder,
        "decoder": decoder,
    }
    for key, mod in modules.items():
        raw_sd = ckpt[key]
        clean_sd = {(k[7:] if k.startswith("module.") else k): v for k, v in raw_sd.items()}
        missing, unexpected = mod.load_state_dict(clean_sd, strict=False)
        # Only InstanceNorm1d default weight=1/bias=0 are missing from the checkpoint.
        assert all(m.endswith(".norm.weight") or m.endswith(".norm.bias") for m in missing), f"{key} missing: {missing}"
        assert not unexpected, f"{key} unexpected: {unexpected}"

    voice_pack = torch.load(model_dir / "voices" / "af_heart.pt", map_location="cpu", weights_only=True)
    seed = 0x4B4F4B4F524F3832

    cases = [
        ("hello_world", "h\u0259l\u02c8O w\u02c8\u025c\u0279ld, \u00f0\u026as \u026az \u0250 t\u02c8\u025bst."),
        ("question_prosody", "k\u0259n j\u02c8u \u0279\u02c8id \u00f0\u0259 m\u02c8\u025bs\u026a\u02a4 \u0259l\u02c8Wd kl\u02c8\u026a\u0279li?"),
        ("fricatives_flaps", "\u0283\u02c8i s\u02c8\u025blz s\u02c8i\u0283\u02cc\u025blz b\u0259s\u02c8Id \u00f0\u0259 w\u02c8\u0254T\u0259\u0279!"),
    ]

    out_path.parent.mkdir(parents=True, exist_ok=True)
    with torch.inference_mode(), open(out_path, "wb") as fp:
        fp.write(b"PKOK1\x00\x00\x00")
        fp.write(struct.pack("<IIQ", len(cases), int(cfg["n_token"]), seed))

        for label, ps in cases:
            ids = [vocab[ch] for ch in ps]
            input_ids = torch.tensor([[0, *ids, 0]], dtype=torch.long)
            ref_s = voice_pack[len(ids) - 1]
            s_dec = ref_s[:, :128]
            s_pro = ref_s[:, 128:]

            bert_out = bert(input_ids, attention_mask=torch.ones_like(input_ids)).last_hidden_state
            d_en = bert_encoder(bert_out).transpose(-1, -2)
            d = predictor.text_encoder(d_en, s_pro)
            x_dur, _ = predictor.lstm(d)
            dur_logits = predictor.duration_proj(x_dur)
            dur = torch.sigmoid(dur_logits).sum(dim=-1)
            pred_dur = torch.round(dur).clamp(min=1).long().squeeze(0)

            indices = torch.repeat_interleave(torch.arange(input_ids.shape[1]), pred_dur)
            aln = torch.zeros((1, input_ids.shape[1], indices.shape[0]), dtype=torch.float32)
            aln[0, indices, torch.arange(indices.shape[0])] = 1.0

            en = d.transpose(-1, -2) @ aln
            x_sh, _ = predictor.shared(en.transpose(-1, -2))
            f0 = x_sh.transpose(-1, -2)
            for blk in predictor.F0:
                f0 = blk(f0, s_pro)
            f0_pred = predictor.F0_proj(f0).squeeze(1)

            n_c = x_sh.transpose(-1, -2)
            for blk in predictor.N:
                n_c = blk(n_c, s_pro)
            n_pred = predictor.N_proj(n_c).squeeze(1)

            t_en = text_encoder(input_ids)
            asr = t_en @ aln
            audio = decoder(asr, f0_pred, n_pred, s_dec, seed)

            label_bytes = label.encode("utf-8")
            ids_arr = np.asarray(ids, dtype="<i4")
            dur_arr = np.ascontiguousarray(pred_dur.numpy(), dtype="<i4")
            f0_arr = np.ascontiguousarray(f0_pred.squeeze(0).numpy(), dtype="<f4")
            n_arr = np.ascontiguousarray(n_pred.squeeze(0).numpy(), dtype="<f4")
            aud_arr = np.ascontiguousarray(audio.numpy(), dtype="<f4")

            fp.write(struct.pack("<IIIII", len(label_bytes), len(ids_arr), len(dur_arr), len(f0_arr), len(aud_arr)))
            fp.write(label_bytes)
            fp.write(ids_arr.tobytes())
            fp.write(dur_arr.tobytes())
            fp.write(f0_arr.tobytes())
            fp.write(n_arr.tobytes())
            fp.write(aud_arr.tobytes())


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--kind", choices=("silero-vad", "whisper", "kokoro"), required=True)
    parser.add_argument("--model-dir", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()

    if args.kind == "silero-vad":
        _write_silero_reference(args.model_dir, args.out)
    elif args.kind == "whisper":
        _write_whisper_reference(args.model_dir, args.out)
    else:
        _write_kokoro_reference(args.model_dir, args.out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
