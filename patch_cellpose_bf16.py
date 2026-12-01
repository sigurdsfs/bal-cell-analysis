"""Make cellpose 4 fall back to float32 on GPUs that cannot do bfloat16.

Run with the cellpose_seg interpreter:   python -I patch_cellpose_bf16.py

WHY: cellpose 4 builds Cellpose-SAM in bfloat16 whenever it is on a GPU, and its command
line (which is what the QuPath extension calls) has no switch to turn that off. A GPU older
than Ampere (compute capability < 8.0) has no bfloat16 matrix multiply, so EVERY tile fails
with CUBLAS_STATUS_NOT_SUPPORTED -- and the extension then reports 0 cells, not an error.
Seen on a Quadro K2200 (Maxwell, compute 5.0). In float32 the same card segments a
1143 px tile in 64-71 s using 3.0 GB of its 4 GB.

The patch changes one line of cellpose/models.py so bfloat16 is used only where the GPU
supports it. Newer GPUs, the CPU and Apple MPS behave exactly as before. Safe to run again:
it does nothing if the line is already patched, and keeps the original as models.py.orig.
A reinstall of cellpose undoes it; install.ps1 runs this after every install.
"""
import pathlib
import shutil
import sys

import cellpose.models as cm

ORIGINAL = "dtype = torch.bfloat16 if use_bfloat16 else torch.float32"
PATCHED = ("dtype = torch.bfloat16 if use_bfloat16 and (self.device.type != \"cuda\" or "
           "torch.cuda.get_device_capability(self.device)[0] >= 8) else torch.float32  "
           "# BAL patch: no bf16 below Ampere")

path = pathlib.Path(cm.__file__)
text = path.read_text(encoding="utf-8")

if PATCHED in text:
    print(f"already patched: {path}")
    sys.exit(0)
if text.count(ORIGINAL) != 1:
    # A cellpose version whose line reads differently. Change nothing rather than guess.
    print(f"NOT PATCHED: expected exactly one line\n    {ORIGINAL}\nin {path}\n"
          "This cellpose version differs from the one the patch was written for (4.2.1.1).")
    sys.exit(2)

backup = path.with_suffix(".py.orig")
if not backup.exists():
    shutil.copy2(path, backup)
path.write_text(text.replace(ORIGINAL, PATCHED), encoding="utf-8")
print(f"patched: {path}  (original kept as {backup.name})")
