"""
Trains Alfred's wake word ("Alfred" / "Hey Alfred") for the phone, openWakeWord-style.

Pipeline (runs on a normal GitHub runner, CPU only):
  1. Thousands of "Alfred" clips from many text-to-speech voices (Indian English included),
     with different speeds/pitches, noise, room echo and phone-mic filtering.
  2. Hard negatives: words that sound close ("alright", "Albert", "Alfredo", "all fed"...) and normal speech.
  3. Lots of real-world negative audio as precomputed openWakeWord features (ACAV100M, part of it).
  4. Features = openWakeWord's fixed melspectrogram + speech-embedding models (the phone runs the same two).
  5. A small network on 16 x 96 features -> "was that Alfred?" (exported to ONNX for the phone).
  6. Report: recall on voices it never trained on, false wakes per hour on ~11 h of other audio.

Outputs (in --out): alfred_ww.onnx, report.json
"""
import argparse
import asyncio
import io
import json
import os
import random
import struct
import subprocess
import sys
import time
from pathlib import Path

import numpy as np

SR = 16000
CLIP = 32000            # 2.0 s -> exactly 16 embedding frames

POSITIVE = ["Alfred", "Alfred.", "Alfred?", "Alfred!", "Hey Alfred", "Hey Alfred.", "Hey, Alfred!", "Okay Alfred",
            "Hi Alfred", "Alfred, are you there?", "Alfred, play music", "Alfred what time is it"]
NEAR = ["alright", "all right then", "Albert", "Alfredo", "all fed", "elf red", "half red", "Al Fred's house",
        "already", "afraid", "Alford", "alfalfa", "a fresh start", "Manfred", "Wilfred", "Winifred", "Frederick",
        "algae", "awful", "I'll find it", "all for it", "offered", "Alfie", "Al", "Fred", "hey everyone",
        "hey Alexa", "hey Siri", "okay Google", "hey Fred", "Alfred Hitchcock movies are great" ]  # last one IS positive-ish; dropped below
NEAR = [n for n in NEAR if "alfred" not in n.lower()]
SENTENCES = [
    "I'll be there in ten minutes.", "Can you pass me the water bottle?", "The meeting got moved to Friday.",
    "We should order food tonight.", "That was a really good movie.", "Where did you keep the keys?",
    "Let me check my calendar first.", "The traffic on the highway was terrible.", "Did you finish the assignment?",
    "Turn left at the next signal.", "It's going to rain this afternoon.", "Call me when you reach home.",
    "I need to buy some groceries.", "The professor extended the deadline.", "Play some music please.",
    "What time does the shuttle leave?", "Send me the file on WhatsApp.", "I'm feeling a bit tired today.",
    "The match starts at seven thirty.", "Remind me to drink water.", "Open the window, it's hot.",
    "Honestly I don't remember.", "He said he will come later.", "Let's go for a walk after dinner.",
    "The data looks a bit noisy.", "Run the regression again with fixed effects.", "Okay, sounds good.",
]


def sh(cmd):
    print("+", cmd, flush=True)
    subprocess.run(cmd, shell=True, check=True)


# ---------------- 1-2. speech clips with edge-tts ----------------

async def tts_all(jobs, out_dir, conc=10):
    import edge_tts
    sem = asyncio.Semaphore(conc)
    done = 0

    async def one(i, text, voice, rate, pitch):
        nonlocal done
        f = out_dir / f"{i:06d}.mp3"
        if f.exists() and f.stat().st_size > 500:
            return
        async with sem:
            for attempt in range(3):
                try:
                    c = edge_tts.Communicate(text, voice, rate=rate, pitch=pitch)
                    await c.save(str(f))
                    break
                except Exception as e:
                    await asyncio.sleep(1 + attempt * 2)
        done += 1
        if done % 200 == 0:
            print(f"  tts {done}/{len(jobs)}", flush=True)

    await asyncio.gather(*[one(i, *j) for i, j in enumerate(jobs)])


def decode(mp3):
    r = subprocess.run(["ffmpeg", "-v", "error", "-i", str(mp3), "-f", "s16le", "-ac", "1", "-ar", str(SR), "-"],
                       capture_output=True)
    return np.frombuffer(r.stdout, dtype=np.int16).astype(np.float32)


def trim(x, thr=0.02):
    if len(x) == 0:
        return x
    a = np.abs(x) / (np.abs(x).max() + 1e-6)
    idx = np.where(a > thr)[0]
    return x[idx[0]: idx[-1] + 1] if len(idx) else x


# ---------------- augmentation ----------------

def pink(n, rnd):
    w = rnd.standard_normal(n)
    f = np.fft.rfft(w)
    f /= np.sqrt(np.arange(1, len(f) + 1))
    p = np.fft.irfft(f, n)
    return p / (np.abs(p).max() + 1e-6)


def room(x, rnd):
    if rnd.random() < 0.4:
        return x
    t60 = rnd.uniform(0.15, 0.7)
    n = int(SR * t60)
    ir = rnd.standard_normal(n) * np.exp(-6.9 * np.arange(n) / n)
    ir[0] = 1.0
    ir /= np.abs(ir).sum() ** 0.5
    y = np.convolve(x, ir)[: len(x)]
    return y / (np.abs(y).max() + 1e-6) * np.abs(x).max()


def phone_mic(x, rnd):
    # crude band-limiting like a phone mic (high-pass ~150 Hz, low-pass 4-7 kHz)
    f = np.fft.rfft(x)
    freqs = np.fft.rfftfreq(len(x), 1 / SR)
    lo, hi = rnd.uniform(80, 250), rnd.uniform(3800, 7500)
    f[(freqs < lo) | (freqs > hi)] *= 0.05
    return np.fft.irfft(f, len(x))


def place(word, rnd, babble=None, end_gap=(0.02, 0.25)):
    """Puts a word into a 2 s window so it ends just before the window ends (like streaming detection)."""
    w = word[: CLIP - 1600]
    out = np.zeros(CLIP, np.float32)
    gap = int(rnd.uniform(*end_gap) * SR)
    start = max(0, CLIP - gap - len(w))
    out[start: start + len(w)] = w[: CLIP - start]
    return out


def mix(clip, rnd, babble_pool):
    peak = rnd.uniform(2000, 22000)
    clip = clip / (np.abs(clip).max() + 1e-6) * peak
    clip = room(clip, rnd)
    snr = rnd.uniform(3, 30)
    noise = pink(CLIP, rnd) if rnd.random() < 0.6 else rnd.standard_normal(CLIP)
    if babble_pool and rnd.random() < 0.35:
        b = babble_pool[rnd.integers(len(babble_pool))]
        s = rnd.integers(0, max(1, len(b) - CLIP))
        seg = b[s: s + CLIP]
        noise[: len(seg)] += seg / (np.abs(seg).max() + 1e-6) * 2
    sig_rms = np.sqrt(np.mean(clip ** 2)) + 1e-6
    noise = noise / (np.sqrt(np.mean(noise ** 2)) + 1e-6) * sig_rms / (10 ** (snr / 20))
    y = phone_mic(clip + noise, rnd) if rnd.random() < 0.7 else clip + noise
    return np.clip(y, -32767, 32767).astype(np.int16)


# ---------------- big negative features (ACAV100M, precomputed) ----------------

def npy_head(url):
    import requests
    r = requests.get(url, headers={"Range": "bytes=0-1023"}, timeout=60)
    b = r.content
    assert b[:6] == b"\x93NUMPY", b[:10]
    major = b[6]
    hl = struct.unpack("<H", b[8:10])[0] if major == 1 else struct.unpack("<I", b[8:12])[0]
    off = (10 if major == 1 else 12) + hl
    header = eval(b[off - hl: off].decode("latin1"))
    return header, off


def npy_partial(url, max_bytes, dest):
    """Downloads only the start of a big .npy (HTTP range) and returns the complete rows."""
    header, off = npy_head(url)
    shape, dtype = header["shape"], np.dtype(header["descr"])
    row = int(np.prod(shape[1:])) * dtype.itemsize
    rows = min(shape[0], (max_bytes - off) // row)
    end = off + rows * row - 1
    sh(f"curl -sL -r 0-{end} -o {dest} '{url}'")
    raw = np.fromfile(dest, dtype=np.uint8)[off: off + rows * row]
    return raw.view(dtype).reshape((rows,) + tuple(shape[1:])), shape


# ---------------- main ----------------

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--work", default="ww_work")
    ap.add_argument("--out", default="ww_out")
    ap.add_argument("--acav_gb", type=float, default=3.0)
    ap.add_argument("--steps", type=int, default=25000)
    ap.add_argument("--mine", default="", help="folder with your own recordings of 'Alfred' (wav, any rate)")
    a = ap.parse_args()
    work, out = Path(a.work), Path(a.out)
    work.mkdir(exist_ok=True); out.mkdir(exist_ok=True)
    rnd = np.random.default_rng(7)
    random.seed(7)
    t0 = time.time()

    # openWakeWord feature models (same files the phone uses)
    models = work / "models"; models.mkdir(exist_ok=True)
    for n in ["melspectrogram.onnx", "embedding_model.onnx"]:
        if not (models / n).exists():
            sh(f"curl -sL -o {models/n} https://github.com/dscripka/openWakeWord/releases/download/v0.5.1/{n}")
    from openwakeword.utils import AudioFeatures
    F = AudioFeatures(melspec_model_path=str(models / "melspectrogram.onnx"),
                      embedding_model_path=str(models / "embedding_model.onnx"), inference_framework="onnx", ncpu=4)

    # voices
    import edge_tts
    voices = [v["ShortName"] for v in asyncio.run(edge_tts.list_voices()) if v["Locale"].startswith("en-")]
    indian = [v for v in voices if v.startswith("en-IN")]
    others = [v for v in voices if not v.startswith("en-IN")]
    random.shuffle(others)
    test_voices = others[:6]
    train_voices = indian * 4 + others[6:]          # Indian English weighted up
    print(f"{len(voices)} English voices; {len(indian)} Indian; test voices: {test_voices}", flush=True)

    rates, pitches = ["-25%", "-12%", "+0%", "+10%", "+22%"], ["-12Hz", "-5Hz", "+0Hz", "+6Hz", "+12Hz"]

    def jobs_for(texts, vs, n):
        return [(random.choice(texts), random.choice(vs), random.choice(rates), random.choice(pitches)) for _ in range(n)]

    sets = {
        "pos_train": jobs_for(POSITIVE, train_voices, 3200),
        "pos_test": jobs_for(POSITIVE, test_voices, 400),
        "near": jobs_for(NEAR, voices, 2400),
        "speech": jobs_for(SENTENCES, voices, 1200),
    }
    audio = {}
    for name, jobs in sets.items():
        d = work / name; d.mkdir(exist_ok=True)
        print(f"TTS {name}: {len(jobs)} clips", flush=True)
        asyncio.run(tts_all(jobs, d))
        clips = [trim(decode(f)) for f in sorted(d.glob("*.mp3"))]
        audio[name] = [c for c in clips if len(c) > 1600]
        print(f"  {name}: {len(audio[name])} usable", flush=True)

    mine = []
    if a.mine and Path(a.mine).exists():
        for f in sorted(Path(a.mine).glob("*")):
            r = subprocess.run(["ffmpeg", "-v", "error", "-i", str(f), "-f", "s16le", "-ac", "1", "-ar", str(SR), "-"], capture_output=True)
            x = trim(np.frombuffer(r.stdout, dtype=np.int16).astype(np.float32))
            if len(x) > 1600:
                mine.append(x)
        print(f"your recordings: {len(mine)}", flush=True)

    babble = audio["speech"]

    def windows(clips, copies, end_gap=(0.02, 0.25)):
        xs = []
        for c in clips:
            for _ in range(copies):
                xs.append(mix(place(c, rnd, end_gap=end_gap), rnd, babble))
        return np.stack(xs)

    def feats(x):
        f = F.embed_clips(x, batch_size=64, ncpu=4)        # [N, frames, 96]
        return f[:, -16:, :].astype(np.float32)

    print("features...", flush=True)
    Xp = feats(windows(audio["pos_train"], 3))
    if mine:
        Xp = np.concatenate([Xp, feats(windows(mine, 40))])
    Xpt = feats(windows(audio["pos_test"], 1))
    Xn_near = feats(windows(audio["near"], 2))
    # normal speech + positives cut off early (half a word is not a wake)
    cut = [c[: int(len(c) * rnd.uniform(0.3, 0.6))] for c in audio["pos_train"][:800]]
    Xn_speech = feats(np.concatenate([windows(audio["speech"], 2, end_gap=(0, 1.0)), windows(cut, 1)]))
    print(f"pos {len(Xp)}, pos_test {len(Xpt)}, near {len(Xn_near)}, speech {len(Xn_speech)}  ({time.time()-t0:.0f}s)", flush=True)

    # big real-world negatives
    base = "https://huggingface.co/datasets/davidscripka/openwakeword_features/resolve/main/"
    try:
        acav, ashape = npy_partial(base + "openwakeword_features_ACAV100M_2000_hrs_16bit.npy", int(a.acav_gb * 1e9), work / "acav.npy")
        print("ACAV part:", acav.shape, "of", ashape, acav.dtype, flush=True)
        if acav.ndim != 3 or acav.shape[1:] != (16, 96):
            raise ValueError(f"unexpected shape {acav.shape}")
    except Exception as e:                       # fall back to our own negatives only
        print("ACAV negatives unavailable:", e, flush=True)
        acav = np.concatenate([Xn_near, Xn_speech]).astype(np.float16)
    try:
        val, vshape = npy_partial(base + "validation_set_features.npy", int(3e9), work / "val.npy")
        print("validation:", val.shape, "of", vshape, val.dtype, flush=True)
    except Exception as e:
        print("validation features unavailable:", e, flush=True)
        val = Xn_speech[:, -1, :].astype(np.float16)

    # Validation stream: first half -> extra real-world negatives for training, second half -> honest test
    vfull = val.astype(np.float16)
    if vfull.ndim == 3 and vfull.shape[1:] != (16, 96):
        vfull = vfull.reshape(-1, 96)
    if vfull.ndim == 2:
        half = len(vfull) // 2
        vtrain_stream, val = vfull[:half], vfull[half:]
        idx = np.arange(0, len(vtrain_stream) - 16, 2)
        vneg = np.stack([vtrain_stream[i:i + 16] for i in idx]).astype(np.float16)
    else:
        half = len(vfull) // 2
        vneg, val = vfull[:half], vfull[half:]
    acav = np.concatenate([acav.astype(np.float16), vneg])
    print("negatives for training:", acav.shape, "| test stream:", val.shape, flush=True)

    # ---------------- train ----------------
    import torch
    import torch.nn as nn
    torch.manual_seed(0)
    net = nn.Sequential(nn.Flatten(), nn.Linear(16 * 96, 128), nn.LayerNorm(128), nn.ReLU(),
                        nn.Linear(128, 128), nn.LayerNorm(128), nn.ReLU(), nn.Linear(128, 1))
    opt = torch.optim.AdamW(net.parameters(), lr=1e-3, weight_decay=1e-3)
    sched = torch.optim.lr_scheduler.OneCycleLR(opt, max_lr=1e-3, total_steps=a.steps)

    Xp_t = torch.tensor(Xp); near_t = torch.tensor(np.concatenate([Xn_near, Xn_speech]))
    acav_n = len(acav)

    def batch():
        ip = torch.randint(len(Xp_t), (128,))
        inr = torch.randint(len(near_t), (128,))
        ia = np.sort(np.random.randint(0, acav_n, 256))
        xa = torch.tensor(acav[ia].astype(np.float32))
        x = torch.cat([Xp_t[ip], near_t[inr], xa])
        y = torch.cat([torch.ones(128), torch.zeros(384)])
        w = torch.cat([torch.ones(128), torch.full((128,), 3.0), torch.full((256,), 1.0)])
        return x, y, w

    for step in range(a.steps):
        x, y, w = batch()
        # negatives matter more as training goes on (fewer false wakes)
        neg_w = 1.0 + 9.0 * step / a.steps
        w = torch.where(y == 0, w * neg_w, w)
        loss = (nn.functional.binary_cross_entropy_with_logits(net(x).squeeze(1), y, reduction="none") * w).mean()
        opt.zero_grad(); loss.backward(); opt.step(); sched.step()
        if step % 2500 == 0:
            print(f"step {step} loss {loss.item():.4f}", flush=True)

    # ---------------- hard negatives: retrain on the clips it still confuses ----------------
    def score_raw(X):
        net.eval()
        with torch.no_grad():
            out = torch.cat([torch.sigmoid(net(torch.tensor(X[i:i + 8192].astype(np.float32))).squeeze(1)) for i in range(0, len(X), 8192)])
        net.train()
        return out.numpy()

    for rnd_i in range(3):
        cand = np.random.choice(len(acav), size=min(len(acav), 600_000), replace=False)
        sc = score_raw(acav[np.sort(cand)])
        hard_idx = np.sort(cand)[np.argsort(-sc)[:30_000]]
        print(f"hard-negative round {rnd_i}: {int((sc > 0.5).sum())} of {len(sc)} negatives still above 0.5", flush=True)
        hard = torch.tensor(acav[hard_idx].astype(np.float32))
        opt2 = torch.optim.AdamW(net.parameters(), lr=2e-4, weight_decay=1e-3)
        for step in range(6000):
            ip = torch.randint(len(Xp_t), (128,))
            ih = torch.randint(len(hard), (192,))
            ia = np.sort(np.random.randint(0, acav_n, 192))
            inr = torch.randint(len(near_t), (64,))
            x = torch.cat([Xp_t[ip], hard[ih], torch.tensor(acav[ia].astype(np.float32)), near_t[inr]])
            y = torch.cat([torch.ones(128), torch.zeros(192 + 192 + 64)])
            w = torch.cat([torch.ones(128), torch.full((192,), 6.0), torch.full((192,), 3.0), torch.full((64,), 3.0)])
            loss = (nn.functional.binary_cross_entropy_with_logits(net(x).squeeze(1), y, reduction="none") * w).mean()
            opt2.zero_grad(); loss.backward(); opt2.step()
        print(f"  round {rnd_i} loss {loss.item():.4f}", flush=True)

    # ---------------- evaluate ----------------
    net.eval()

    def score(X):
        with torch.no_grad():
            return torch.sigmoid(torch.cat([net(torch.tensor(X[i:i + 4096])).squeeze(1) for i in range(0, len(X), 4096)])).numpy()

    sp = score(Xpt)
    sn = score(Xn_near)
    # validation: continuous stream of embeddings (frames x 96) -> sliding 16-frame windows (80 ms steps)
    v = val.astype(np.float32)
    if v.ndim == 2:
        idx = np.arange(0, len(v) - 16)
        vs = np.concatenate([score(np.stack([v[i:i + 16] for i in idx[j:j + 20000]])) for j in range(0, len(idx), 20000)])
        hours = len(v) * 0.08 / 3600
    else:
        vs = score(v); hours = len(v) * 0.08 / 3600 * 1.0
    report = {"test_voices": test_voices, "val_hours": round(hours, 2), "thresholds": {}}
    for t in [0.3, 0.5, 0.7, 0.8, 0.9, 0.95, 0.98, 0.99]:
        # count separate false wakes (a run of frames above threshold = one wake)
        above = vs > t
        fw = int(np.sum(above[1:] & ~above[:-1]) + (above[0] if len(above) else 0))
        report["thresholds"][str(t)] = {"recall_new_voices": round(float((sp > t).mean()), 3),
                                        "near_words_false": round(float((sn > t).mean()), 3),
                                        "false_wakes_per_hour": round(fw / max(hours, 1e-6), 2)}
    print(json.dumps(report, indent=1), flush=True)

    # pick: best recall with < 0.5 false wakes/hour
    ok = [(float(t), r) for t, r in report["thresholds"].items() if r["false_wakes_per_hour"] < 0.5]
    best = max(ok, key=lambda z: z[1]["recall_new_voices"]) if ok else (0.99, report["thresholds"]["0.99"])
    report["recommended_threshold"] = best[0]

    class WithSigmoid(nn.Module):
        def __init__(self, m): super().__init__(); self.m = m
        def forward(self, x): return torch.sigmoid(self.m(x))

    torch.onnx.export(WithSigmoid(net), torch.zeros(1, 16, 96), str(out / "alfred_ww.onnx"),
                      input_names=["input"], output_names=["score"], opset_version=13,
                      dynamic_axes={"input": {0: "batch"}, "score": {0: "batch"}}, dynamo=False)
    (out / "report.json").write_text(json.dumps(report, indent=1))
    print("done", f"{time.time()-t0:.0f}s", "threshold", best[0], flush=True)


if __name__ == "__main__":
    main()
