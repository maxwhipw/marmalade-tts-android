"""#257: data-curator #154 gen.py's model text (takuma104 text.normalize + a final stop), so ONNX and PyTorch
renders read identical text. JA_TRAIN points at data-curator's vendored ja_train/ (read in place)."""
import os
import sys

sys.path.insert(0, os.environ["JA_TRAIN"])
from text import normalize  # noqa: E402


def model_text(t: str) -> str:
    t = normalize(t)
    return t if t and t[-1] in ".!?…" else t + "."
