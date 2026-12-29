# text-model — internal multilingual toxicity service (classifier + second-opinion guard). One Dockerfile, two targets:
#   runtime : the service. Offline (weights come from the HF_HOME volume), non-root, no access log, ONE worker.
#   init    : downloads the two pinned revisions once into the volume (needs the internet; run only after approval).
# Build:  docker build --target runtime -t nibras/text-model:${TAG} services/text-model
#         docker build --target init    -t nibras/text-model-init:${TAG} services/text-model
# TO-PIN: BASE_IMAGE to an immutable digest, and the requirement versions, after the first real run. NOT BUILT here (no docker daemon).
ARG BASE_IMAGE=python:3.12-slim
FROM ${BASE_IMAGE} AS base
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 PIP_NO_CACHE_DIR=1 HF_HOME=/models
WORKDIR /srv

FROM base AS init
COPY requirements-init.txt .
RUN pip install -r requirements-init.txt
COPY scripts ./scripts
CMD ["python", "scripts/download_weights.py"]

FROM base AS runtime
COPY requirements.txt .
RUN pip install -r requirements.txt && useradd --system --uid 10001 --no-create-home tm
COPY classify_service.py ./
ENV HF_HUB_OFFLINE=1 TRANSFORMERS_OFFLINE=1 HF_HUB_DISABLE_TELEMETRY=1 HOME=/tmp TMPDIR=/tmp
USER 10001
EXPOSE 8090
# No access log (it would carry request lines), one worker (the models live in this process), no server header.
CMD ["uvicorn", "classify_service:app", "--host", "0.0.0.0", "--port", "8090", "--workers", "1", "--no-access-log", "--no-server-header"]
