"""Pane: checks the LaMa fill model the app ships, the way the app calls it.

Builds a test picture (sky gradient with a dark blob), masks the blob, runs the model with
the app's inputs, and prints the model's inputs/outputs and what came out inside the mask.
"""
import sys
import numpy as np
import onnxruntime as ort

path = sys.argv[1]
so = ort.SessionOptions()
so.add_session_config_entry("session.disable_quant_qdq", "1")
s = ort.InferenceSession(path, so, providers=["CPUExecutionProvider"])
print("inputs:", [(i.name, i.shape, i.type) for i in s.get_inputs()])
print("outputs:", [(o.name, o.shape, o.type) for o in s.get_outputs()])

N = 512
y, x = np.mgrid[0:N, 0:N]
img = np.zeros((3, N, N), np.float32)
img[0] = 0.55 + 0.3 * y / N
img[1] = 0.6 + 0.2 * y / N
img[2] = 0.7 + 0.1 * y / N
blob = ((x - 256) ** 2 / 90 ** 2 + (y - 256) ** 2 / 140 ** 2) < 1
img[:, blob] = 0.05
mask = blob.astype(np.float32)[None, None]

def run(image, m, label):
    names = [i.name for i in s.get_inputs()]
    mname = next((n for n in names if "mask" in n.lower()), names[1])
    iname = next(n for n in names if n != mname)
    out = s.run(None, {iname: image[None], mname: m})[0][0]
    inside = out[:, blob]
    print(f"{label}: out range {out.min():.3f}..{out.max():.3f}; inside mask mean {inside.mean(axis=1)}; "
          f"outside mean {out[:, ~blob].mean(axis=1)}")

blank = img.copy(); blank[:, blob] = 0
run(blank, mask, "blanked input, mask 1=fill")
run(img, mask, "raw input, mask 1=fill")
run(blank, 1 - mask, "blanked input, mask inverted")
run(blank, mask * 255, "blanked input, mask 0/255")
