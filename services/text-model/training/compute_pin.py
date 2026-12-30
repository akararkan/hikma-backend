"""compute_pin.py - prints the pin of a local model folder: the first 40 hex characters of the SHA-256 of model.safetensors.
Use it as MODEL_REVISION when MODEL_ID is the absolute path of that folder. Usage: python compute_pin.py /path/to/model-v1"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from classify_service import local_model_pin  # noqa: E402

if __name__ == "__main__":
    if len(sys.argv) != 2 or not os.path.isabs(sys.argv[1]):
        sys.exit("usage: python compute_pin.py /absolute/path/to/model-folder")
    print(local_model_pin(sys.argv[1]))
