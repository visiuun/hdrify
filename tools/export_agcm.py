"""
Converts the AGCM checkpoint (HDRTVNet++, MIT licence) into the flat weight file the app loads,
and writes reference fixtures so the Kotlin and GPU implementations can be checked against PyTorch.

    python tools/export_agcm.py                      # writes app/src/main/assets/agcm.bin
    python tools/export_agcm.py --fixture frame.png  # also writes app/src/test/resources/agcm_fixture.bin

agcm.bin layout (little endian):
    "AGCM" magic, int32 version (1), int32 tensor count, then per tensor:
    int32 name length, UTF-8 name, int32 rank, int32 dims[rank], float32 data[prod(dims)]

The app computes the condition image with a 4x4 box average instead of MATLAB bicubic;
--fixture prints how much that changes the output so the difference stays visible.
"""
import argparse
import os
import struct
import sys

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def color_block(cin, cout, norm):
    layers = [nn.Conv2d(cin, cout, 1), nn.AvgPool2d(3, stride=2, padding=1, count_include_pad=True), nn.LeakyReLU(0.2)]
    if norm:
        layers.append(nn.InstanceNorm2d(cout, affine=True))
    return layers


class ColorCondition(nn.Module):
    def __init__(self, out_c=6):
        super().__init__()
        self.model = nn.Sequential(
            *color_block(3, 16, True), *color_block(16, 32, True), *color_block(32, 64, True),
            *color_block(64, 128, True), *color_block(128, 128, False),
            nn.Dropout(0.5), nn.Conv2d(128, out_c, 1), nn.AdaptiveAvgPool2d(1),
        )

    def forward(self, x):
        return self.model(x)


class AGCM(nn.Module):
    """ConditionNet from HDRTVNet++ (codes/models/modules/Condition_arch.py), cond_c = 6."""

    def __init__(self, nf=64, cond_c=6):
        super().__init__()
        self.classifier = ColorCondition(cond_c)
        self.cond_scale_first = nn.Linear(cond_c, nf)
        self.cond_scale_HR = nn.Linear(cond_c, nf)
        self.cond_scale_last = nn.Linear(cond_c, 3)
        self.cond_shift_first = nn.Linear(cond_c, nf)
        self.cond_shift_HR = nn.Linear(cond_c, nf)
        self.cond_shift_last = nn.Linear(cond_c, 3)
        self.conv_first = nn.Conv2d(3, nf, 1)
        self.HRconv = nn.Conv2d(nf, nf, 1)
        self.conv_last = nn.Conv2d(nf, 3, 1)

    def condition(self, cond):
        return self.classifier(cond).flatten(1)

    def forward(self, content, fea):
        def mod(x, s, b):
            return x * s.view(1, -1, 1, 1) + b.view(1, -1, 1, 1) + x

        out = F.relu(mod(self.conv_first(content), self.cond_scale_first(fea), self.cond_shift_first(fea)))
        out = F.relu(mod(self.HRconv(out), self.cond_scale_HR(fea), self.cond_shift_HR(fea)))
        return mod(self.conv_last(out), self.cond_scale_last(fea), self.cond_shift_last(fea))


def load():
    net = AGCM()
    sd = torch.load(os.path.join(ROOT, "tools", "model", "AGCM.pth"), map_location="cpu", weights_only=True)
    net.load_state_dict(sd, strict=True)
    return net.eval(), sd


def write_weights(sd, path):
    with open(path, "wb") as f:
        f.write(b"AGCM")
        f.write(struct.pack("<ii", 1, len(sd)))
        for name, t in sd.items():
            a = t.detach().float().numpy()
            a = a.reshape(a.shape[:2]) if a.ndim == 4 else a  # 1x1 conv kernels -> [out, in]
            b = name.encode()
            f.write(struct.pack("<i", len(b)) + b)
            f.write(struct.pack("<i", a.ndim) + struct.pack(f"<{a.ndim}i", *a.shape))
            f.write(a.astype("<f4").tobytes())
    print(f"wrote {path} ({os.path.getsize(path)} bytes)")


def box_down4(img):
    """What the app does: average each 4x4 block (crop to a multiple of 4)."""
    c, h, w = img.shape[1:]
    img = img[:, :, : h - h % 4, : w - w % 4]
    return F.avg_pool2d(img, 4)


def read_png(path):
    from PIL import Image

    im = np.asarray(Image.open(path).convert("RGB"), dtype=np.float32) / 255.0
    return torch.from_numpy(im).permute(2, 0, 1)[None]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--fixture", help="PNG frame to build a test fixture from")
    ap.add_argument("--size", default="384x216", help="fixture size WxH (frame is resized first)")
    args = ap.parse_args()

    net, sd = load()
    write_weights(sd, os.path.join(ROOT, "app", "src", "main", "assets", "agcm.bin"))
    if not args.fixture:
        return

    full = read_png(args.fixture)
    with torch.no_grad():
        # How much does box vs bicubic downscaling of the condition image matter?
        fea_box = net.condition(box_down4(full))
        fea_bic = net.condition(F.interpolate(full, scale_factor=0.25, mode="bicubic", antialias=True, align_corners=False))
        out_box = net(full, fea_box).clamp(0, 1)
        out_bic = net(full, fea_bic).clamp(0, 1)
        print("condition box    ", fea_box.numpy().round(4))
        print("condition bicubic", fea_bic.numpy().round(4))
        print("max |box - bicubic| output (PQ code values /1023):", float((out_box - out_bic).abs().max()) * 1023)
        pq = out_box[0]
        print("output PQ range", float(pq.min()), float(pq.max()))

        # Small fixture: resized frame, its condition, and the network output.
        w, h = map(int, args.size.split("x"))
        small = F.interpolate(full, size=(h, w), mode="area")
        small = (small * 255).round() / 255  # exactly representable as 8-bit
        fea = net.condition(box_down4(small))
        out = net(small, fea)

    path = os.path.join(ROOT, "app", "src", "test", "resources", "agcm_fixture.bin")
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(struct.pack("<ii", w, h))
        f.write((small[0].permute(1, 2, 0).numpy() * 255).round().astype(np.uint8).tobytes())  # RGB8, row-major
        f.write(fea[0].numpy().astype("<f4").tobytes())  # 6 floats
        f.write(out[0].permute(1, 2, 0).numpy().astype("<f4").tobytes())  # RGB float, unclamped
    print(f"wrote {path}")


if __name__ == "__main__":
    sys.exit(main())
