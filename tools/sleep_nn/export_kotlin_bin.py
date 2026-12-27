#!/usr/bin/env python3
"""
Fold BatchNorm1d into Conv1d weights and export TaktRrSleepNet v2 (24M Multi-Cohort)
to a compact little-endian float32 binary file (`app/src/main/resources/takt_rr_sleep_nn_v2.bin`)
for zero-dependency pure-Kotlin inference on both Android and JVM unit tests.

Binary format (magic "TRSN", version=1, all little-endian):
  Header: 4B magic ("TRSN") + int32 version (1) + int32 in_ch (16) + int32 hidden (64) + int32 num_classes (4)
  Tensors in exact order (float32, C-contiguous):
    1. stem1_w (24, 16, 3), stem1_b (24)   [bn1[0:24] folded]
    2. stem2_w (24, 16, 7), stem2_b (24)   [bn1[24:48] folded]
    3. stem3_w (16, 16, 15), stem3_b (16)  [bn1[48:64] folded]
    4. conv2_w (64, 64, 5), conv2_b (64)   [bn2 folded]
    5. gru_l0_fwd: weight_ih (192, 64), weight_hh (192, 64), bias_ih (192), bias_hh (192)
    6. gru_l0_rev: weight_ih (192, 64), weight_hh (192, 64), bias_ih (192), bias_hh (192)
    7. gru_l1_fwd: weight_ih (192, 128), weight_hh (192, 64), bias_ih (192), bias_hh (192)
    8. gru_l1_rev: weight_ih (192, 128), weight_hh (192, 64), bias_ih (192), bias_hh (192)
    9. head0_w (64, 128), head0_b (64)
   10. head3_w (4, 64), head3_b (4)
"""
import json
import os
import struct

import numpy as np
import torch
import torch.nn.functional as F

from train_rr_sleep_nn import ART_DIR, NUM_FEATURES, TaktRrSleepNet

ROOT = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(ROOT, "..", ".."))
PT_PATH = os.path.join(ART_DIR, "takt_rr_sleep_nn_v2.pt")
OUT_BIN = os.path.join(REPO, "app", "src", "main", "resources", "takt_rr_sleep_nn_v2.bin")
PARITY_JSON = os.path.join(REPO, "app", "src", "test", "resources", "takt_rr_sleep_nn_parity.json")


def fold_conv_bn(conv_w: np.ndarray, conv_b: np.ndarray, bn_w, bn_b, bn_mean, bn_var, eps: float):
    scale = bn_w / np.sqrt(bn_var + eps)
    w_folded = conv_w * scale[:, None, None]
    b_folded = (conv_b - bn_mean) * scale + bn_b
    return w_folded.astype(np.float32), b_folded.astype(np.float32)


def main():
    model = TaktRrSleepNet().eval()
    sd = torch.load(PT_PATH, map_location="cpu", weights_only=True)
    model.load_state_dict(sd)

    # Fold bn1 across concatenated [stem1(24), stem2(24), stem3(16)]
    bn1_w = model.bn1.weight.detach().numpy()
    bn1_b = model.bn1.bias.detach().numpy()
    bn1_m = model.bn1.running_mean.detach().numpy()
    bn1_v = model.bn1.running_var.detach().numpy()
    bn1_eps = float(model.bn1.eps)

    s1_w, s1_b = fold_conv_bn(
        model.stem1.weight.detach().numpy(), model.stem1.bias.detach().numpy(),
        bn1_w[0:24], bn1_b[0:24], bn1_m[0:24], bn1_v[0:24], bn1_eps
    )
    s2_w, s2_b = fold_conv_bn(
        model.stem2.weight.detach().numpy(), model.stem2.bias.detach().numpy(),
        bn1_w[24:48], bn1_b[24:48], bn1_m[24:48], bn1_v[24:48], bn1_eps
    )
    s3_w, s3_b = fold_conv_bn(
        model.stem3.weight.detach().numpy(), model.stem3.bias.detach().numpy(),
        bn1_w[48:64], bn1_b[48:64], bn1_m[48:64], bn1_v[48:64], bn1_eps
    )

    c2_w, c2_b = fold_conv_bn(
        model.conv2.weight.detach().numpy(), model.conv2.bias.detach().numpy(),
        model.bn2.weight.detach().numpy(), model.bn2.bias.detach().numpy(),
        model.bn2.running_mean.detach().numpy(), model.bn2.running_var.detach().numpy(),
        float(model.bn2.eps)
    )

    # Verify algebraic BN folding matches PyTorch exact output (<1e-5)
    rng = np.random.default_rng(12345)
    x_np = rng.standard_normal((1, 40, NUM_FEATURES)).astype(np.float32)
    with torch.no_grad():
        ref_logits = model(torch.from_numpy(x_np)).squeeze(0).numpy()

        xt = torch.from_numpy(x_np).transpose(1, 2)
        h1 = torch.cat([
            F.conv1d(xt, torch.from_numpy(s1_w), torch.from_numpy(s1_b), padding=1),
            F.conv1d(xt, torch.from_numpy(s2_w), torch.from_numpy(s2_b), padding=3),
            F.conv1d(xt, torch.from_numpy(s3_w), torch.from_numpy(s3_b), padding=7),
        ], dim=1)
        h1 = F.gelu(h1)
        h2 = h1 + F.gelu(F.conv1d(h1, torch.from_numpy(c2_w), torch.from_numpy(c2_b), padding=2))
        gru_out, _ = model.gru(h2.transpose(1, 2))
        folded_logits = model.head(gru_out).squeeze(0).numpy()

    fold_diff = float(np.max(np.abs(ref_logits - folded_logits)))
    print(f"BN-fold max abs diff vs PyTorch: {fold_diff:.2e}")
    assert fold_diff < 1e-5, f"BN fold diff too large: {fold_diff}"

    tensors = [
        s1_w, s1_b,
        s2_w, s2_b,
        s3_w, s3_b,
        c2_w, c2_b,
        sd["gru.weight_ih_l0"].numpy(), sd["gru.weight_hh_l0"].numpy(),
        sd["gru.bias_ih_l0"].numpy(), sd["gru.bias_hh_l0"].numpy(),
        sd["gru.weight_ih_l0_reverse"].numpy(), sd["gru.weight_hh_l0_reverse"].numpy(),
        sd["gru.bias_ih_l0_reverse"].numpy(), sd["gru.bias_hh_l0_reverse"].numpy(),
        sd["gru.weight_ih_l1"].numpy(), sd["gru.weight_hh_l1"].numpy(),
        sd["gru.bias_ih_l1"].numpy(), sd["gru.bias_hh_l1"].numpy(),
        sd["gru.weight_ih_l1_reverse"].numpy(), sd["gru.weight_hh_l1_reverse"].numpy(),
        sd["gru.bias_ih_l1_reverse"].numpy(), sd["gru.bias_hh_l1_reverse"].numpy(),
        sd["head.0.weight"].numpy(), sd["head.0.bias"].numpy(),
        sd["head.3.weight"].numpy(), sd["head.3.bias"].numpy(),
    ]

    os.makedirs(os.path.dirname(OUT_BIN), exist_ok=True)
    with open(OUT_BIN, "wb") as f:
        f.write(b"TRSN")
        f.write(struct.pack("<iiii", 1, NUM_FEATURES, 64, 4))
        total_floats = 0
        for t in tensors:
            arr = np.ascontiguousarray(t, dtype="<f4")
            f.write(arr.tobytes())
            total_floats += arr.size

    print(f"Exported {OUT_BIN}: {os.path.getsize(OUT_BIN)/1024:.1f} KB ({total_floats:,} float32 weights)")

    # Write compact golden parity test fixture for Kotlin unit test verification
    os.makedirs(os.path.dirname(PARITY_JSON), exist_ok=True)
    with open(PARITY_JSON, "w") as f:
        json.dump({
            "epochs": 40,
            "features": NUM_FEATURES,
            "x": x_np[0].tolist(),
            "logits": ref_logits.tolist(),
        }, f)
    print(f"Exported parity fixture: {PARITY_JSON}")


if __name__ == "__main__":
    main()
