# SPDX-License-Identifier: GPL-3.0-only
"""从本地固定拼图生成稀疏 RGB 参考值，仅随诊断包交付。"""
from pathlib import Path
from subprocess import check_output

folder = Path(__file__).resolve().parents[4] / "outputs/preview-lab"
for i, (w, h) in enumerate([(1360, 2400)] * 2 + [(2360, 1360)] * 2 + [(2400, 1340)]):
    pixels = check_output(["ffmpeg", "-v", "error", "-i", str(folder / f"{i}.heic"),
                           "-frames:v", "1", "-pix_fmt", "rgb24", "-f", "rawvideo", "-"])
    assert len(pixels) == w*h*3
    data = bytearray()
    for row in range(160):
        for col in range(160):
            y = (2*row+1)*h//640*2
            x = (2*col+1)*w//640*2
            offset = (y*w+x)*3
            data.extend(pixels[offset:offset+3])
    (folder / f"{i}.rgb").write_bytes(data)
