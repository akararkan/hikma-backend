# shieldgemma-ai — one Dockerfile, two targets:
#   runtime : the service (no token, no internet needed, read-only rootfs friendly)
#   init    : downloads the pinned weights once, with HF_TOKEN (the only place the token exists)
#
# Build:   docker build --target runtime -t nibras/shieldgemma2-api:${TAG} services/shieldgemma-ai
#          docker build --target init    -t nibras/shieldgemma2-init:${TAG} services/shieldgemma-ai
#
# TO-PIN: replace BASE_IMAGE with an immutable digest (python@sha256:… or a pytorch/cuda image digest) once the CUDA version
# of the target GPU host is known. NOT BUILT in the authoring environment (no docker daemon / GPU there).
ARG BASE_IMAGE=pytorch/pytorch:2.5.1-cuda12.4-cudnn9-runtime

FROM ${BASE_IMAGE} AS base
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 PIP_NO_CACHE_DIR=1
WORKDIR /srv
COPY app ./app
COPY policies ./policies
COPY scripts ./scripts

FROM base AS init
COPY requirements-init.txt .
RUN pip install -r requirements-init.txt
# Runs as root only so it can write the weights volume; it has no listening port and exits when done.
CMD ["python", "scripts/download_weights.py"]

FROM base AS runtime
COPY requirements.txt .
RUN pip install -r requirements.txt \
 && useradd --system --uid 10001 --no-create-home sg2
# The whole point of this container: it never reaches the network (also enforced by the compose network) …
ENV HF_HUB_OFFLINE=1 TRANSFORMERS_OFFLINE=1 HF_HUB_DISABLE_TELEMETRY=1 \
    MODEL_PATH=/models/shieldgemma2 POLICY_PACK_DIR=/srv/policies \
    HOME=/tmp TMPDIR=/tmp
USER 10001
EXPOSE 8001
# ONE worker process: the model lives in this process's GPU memory; concurrency is bounded inside it (MAX_QUEUE).
CMD ["uvicorn", "app.main:app_from_env", "--factory", "--host", "0.0.0.0", "--port", "8001", "--workers", "1", "--no-server-header", "--timeout-graceful-shutdown", "60"]
