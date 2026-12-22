"""
Alfred's online brain on Modal: a big model (Qwen 3.5 9B) that answers questions properly.

- Runs only when Alfred asks something; switches off 5 minutes after the last question (billed per second).
- Serves an OpenAI-style API (llama.cpp server) protected by a key only Alfred knows.
- The model file is downloaded once into a Modal Volume and reused.

Deploy:  modal deploy online/alfred_brain_modal.py   (the GitHub workflow "Deploy online brain" does this)
"""
import os
import subprocess

import modal

MODEL = os.environ.get("ALFRED_ONLINE_MODEL", "unsloth/Qwen3.5-9B-GGUF:Q4_K_M")

image = (
    modal.Image.from_registry("ghcr.io/ggml-org/llama.cpp:server-cuda", add_python="3.12")
    .entrypoint([])
    .env({"LLAMA_CACHE": "/models", "ALFRED_ONLINE_MODEL": MODEL})
)
models = modal.Volume.from_name("alfred-models", create_if_missing=True)
app = modal.App("alfred-brain")


@app.function(
    image=image,
    gpu="T4",
    volumes={"/models": models},
    secrets=[modal.Secret.from_name("alfred-brain-key")],
    scaledown_window=300,        # stay warm 5 minutes after the last question
    timeout=60 * 60,
    max_containers=1,            # never more than one GPU at a time (cost cap)
)
@modal.concurrent(max_inputs=4)
@modal.web_server(port=8080, startup_timeout=900)
def serve():
    exe = next(p for p in ("/app/llama-server", "/usr/local/bin/llama-server", "llama-server")
               if p == "llama-server" or os.path.exists(p))
    subprocess.Popen([
        exe, "-hf", MODEL,
        "--host", "0.0.0.0", "--port", "8080",
        "--api-key", os.environ["ALFRED_KEY"],
        "-ngl", "999",            # whole model on the GPU
        "-c", "16384", "--parallel", "2",
        "--jinja",                # model's own chat template (thinking can be switched off per request)
        "--no-webui",
    ])
