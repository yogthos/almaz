#!/usr/bin/env python3
"""Export the official Real-ESRGAN_x4plus checkpoint (xinntao/Real-ESRGAN;
BSD-3-Clause) to ONNX for the almaz inference layer.

The RRDBNet architecture is defined inline (a faithful transcription of
basicsr/archs/rrdbnet_arch.py and realesrgan/archs/srvgg_arch.py's sibling
RRDBNet) so no Real-ESRGAN/basicsr checkout is needed.

Usage:
  python export_esrgan.py <checkpoint.pth> <output.onnx> [--size 128]

  --size N      static NxN input (CoreML compiles static shapes best)

Checkpoint (from the Real-ESRGAN release):
  https://github.com/xinntao/Real-ESRGAN/releases/download/v0.1.0/RealESRGAN_x4plus.pth

Input/output: "image" -> "output", NCHW float32 RGB in [0,1]. The model
upscales 4x internally; the exported graph box-averages the 4x output back to
the input size and clamps to [0,1], so it runs as a strong same-size
sharpening/enhancement pass in almaz's tiled pipeline.
"""

import argparse

import torch
import torch.nn as nn
import torch.nn.functional as F


class ResidualDenseBlock(nn.Module):
    def __init__(self, num_feat=64, num_grow_ch=32):
        super().__init__()
        self.conv1 = nn.Conv2d(num_feat, num_grow_ch, 3, 1, 1)
        self.conv2 = nn.Conv2d(num_feat + num_grow_ch, num_grow_ch, 3, 1, 1)
        self.conv3 = nn.Conv2d(num_feat + 2 * num_grow_ch, num_grow_ch, 3, 1, 1)
        self.conv4 = nn.Conv2d(num_feat + 3 * num_grow_ch, num_grow_ch, 3, 1, 1)
        self.conv5 = nn.Conv2d(num_feat + 4 * num_grow_ch, num_feat, 3, 1, 1)
        self.lrelu = nn.LeakyReLU(negative_slope=0.2, inplace=True)

    def forward(self, x):
        x1 = self.lrelu(self.conv1(x))
        x2 = self.lrelu(self.conv2(torch.cat((x, x1), 1)))
        x3 = self.lrelu(self.conv3(torch.cat((x, x1, x2), 1)))
        x4 = self.lrelu(self.conv4(torch.cat((x, x1, x2, x3), 1)))
        x5 = self.conv5(torch.cat((x, x1, x2, x3, x4), 1))
        return x5 * 0.2 + x


class RRDB(nn.Module):
    def __init__(self, num_feat, num_grow_ch=32):
        super().__init__()
        self.rdb1 = ResidualDenseBlock(num_feat, num_grow_ch)
        self.rdb2 = ResidualDenseBlock(num_feat, num_grow_ch)
        self.rdb3 = ResidualDenseBlock(num_feat, num_grow_ch)

    def forward(self, x):
        out = self.rdb3(self.rdb2(self.rdb1(x)))
        return out * 0.2 + x


class RRDBNet(nn.Module):
    def __init__(self, num_feat=64, num_block=23, num_grow_ch=32):
        super().__init__()
        self.conv_first = nn.Conv2d(3, num_feat, 3, 1, 1)
        self.body = nn.Sequential(*[RRDB(num_feat, num_grow_ch) for _ in range(num_block)])
        self.conv_body = nn.Conv2d(num_feat, num_feat, 3, 1, 1)
        self.conv_up1 = nn.Conv2d(num_feat, num_feat, 3, 1, 1)
        self.conv_up2 = nn.Conv2d(num_feat, num_feat, 3, 1, 1)
        self.conv_hr = nn.Conv2d(num_feat, num_feat, 3, 1, 1)
        self.conv_last = nn.Conv2d(num_feat, 3, 3, 1, 1)
        self.lrelu = nn.LeakyReLU(negative_slope=0.2, inplace=True)

    def forward(self, x):
        feat = self.conv_first(x)
        feat = feat + self.conv_body(self.body(feat))
        feat = self.lrelu(self.conv_up1(F.interpolate(feat, scale_factor=2, mode="nearest")))
        feat = self.lrelu(self.conv_up2(F.interpolate(feat, scale_factor=2, mode="nearest")))
        out = self.conv_last(self.lrelu(self.conv_hr(feat)))
        return F.avg_pool2d(out, 4, 4).clamp(0.0, 1.0)


def load(checkpoint):
    net = RRDBNet()
    ckpt = torch.load(checkpoint, map_location="cpu", weights_only=True)
    state = ckpt.get("params_ema", ckpt.get("params", ckpt))
    net.load_state_dict(state, strict=True)
    return net.eval()


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("checkpoint")
    ap.add_argument("output")
    ap.add_argument("--size", type=int, default=128)
    a = ap.parse_args()
    net = load(a.checkpoint)
    with torch.no_grad():
        torch.onnx.export(net, torch.rand(1, 3, a.size, a.size), a.output, input_names=["image"],
                          output_names=["output"], opset_version=17, do_constant_folding=True,
                          dynamo=False)
    print("wrote", a.output)
