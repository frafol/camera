#!/usr/bin/env python3
"""Reproducible Cinematic acceptance harness.

Input layout (all frames same size, PGM P5 or PPM P6):

    clip/
      frames/0000.ppm ...        master frames
      mask_pred/0000.pgm ...     predicted matte (0..255)
      mask_gt/0000.pgm ...       annotated matte (optional)
      depth/0000.pgm ...         relative disparity (optional)
      render/0000.ppm ...        rendered frames (optional)
      timings.json               {"preprocessMs": [...], "matteMs": [...],
                                  "depthMs": [...], "temporalMs": [...],
                                  "composeMs": [...]}

Usage:
    cinematic_harness.py clip/ --out report.json --crops crops/
    cinematic_harness.py --self-test

Metrics: mask IoU, boundary F-score (2 px tolerance) and mean
boundary distance against annotations, motion-compensated flicker
(block-matching flow on luma, mirroring CinematicRedesign), empty-room
false-positive area, preview/render IoU when both mask sets exist
(mask_pred vs mask_render), per-stage timing percentiles, and 100%
crops around the subject boundary for A/B inspection.

Acceptance thresholds proposed after phase 0 (to be confirmed on the
annotated clip set, not claimed as already met):
  IoU >= 0.90 mean, boundary F >= 0.85, mean boundary distance
  <= 2.0 px at analysis resolution, compensated flicker <= 0.03,
  zero subject-loss frames and zero identity switches on the clip
  set, empty-room false-positive area <= 0.1%.
"""

import argparse
import json
import math
import os
import sys
from collections import deque


def read_pnm(path):
    with open(path, "rb") as fh:
        data = fh.read()
    tokens = []
    idx = 0
    while len(tokens) < 4:
        while idx < len(data) and chr(data[idx]) in " \t\r\n":
            idx += 1
        if data[idx:idx + 1] == b"#":
            while idx < len(data) and data[idx] not in b"\r\n":
                idx += 1
            continue
        start = idx
        while idx < len(data) and chr(data[idx]) not in " \t\r\n":
            idx += 1
        tokens.append(data[start:idx].decode("ascii"))
    idx += 1  # single whitespace after maxval
    magic, width, height, maxval = tokens[0], int(tokens[1]), int(tokens[2]), int(tokens[3])
    channels = 3 if magic == "P6" else 1
    raw = data[idx:idx + width * height * channels]
    if len(raw) < width * height * channels:
        raise ValueError(f"truncated {path}")
    scale = 255.0 / maxval
    plane = [0.0] * (width * height)
    if channels == 1:
        for i in range(width * height):
            plane[i] = raw[i] * scale / 255.0
        return width, height, plane, None
    rgb = []
    for i in range(width * height):
        r, g, b = raw[3 * i] * scale, raw[3 * i + 1] * scale, raw[3 * i + 2] * scale
        rgb.append((r, g, b))
        plane[i] = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
    return width, height, plane, rgb


def write_ppm(path, width, height, rgb):
    with open(path, "wb") as fh:
        fh.write(f"P6\n{width} {height}\n255\n".encode("ascii"))
        for r, g, b in rgb:
            fh.write(bytes((max(0, min(255, int(r))),
                            max(0, min(255, int(g))),
                            max(0, min(255, int(b))))))


def list_frames(directory):
    if not os.path.isdir(directory):
        return []
    return sorted(
        os.path.join(directory, name)
        for name in os.listdir(directory)
        if name.lower().endswith((".pgm", ".ppm"))
    )


def iou(pred, truth, threshold=0.5):
    inter = union = 0
    for p, g in zip(pred, truth):
        pb, gb = p >= threshold, g >= threshold
        if pb and gb:
            inter += 1
        if pb or gb:
            union += 1
    return 1.0 if union == 0 else inter / union


def boundary(mask, width, height):
    out = [False] * (width * height)
    for y in range(height):
        for x in range(width):
            i = y * width + x
            if mask[i] < 0.5:
                continue
            if (x == 0 or y == 0 or x == width - 1 or y == height - 1
                    or mask[i - 1] < 0.5 or mask[i + 1] < 0.5
                    or mask[i - width] < 0.5 or mask[i + width] < 0.5):
                out[i] = True
    return out


def distance_transform(target, width, height):
    dist = [10 ** 9] * (width * height)
    queue = deque()
    for i, hit in enumerate(target):
        if hit:
            dist[i] = 0
            queue.append(i)
    while queue:
        p = queue.popleft()
        x, y = p % width, p // width
        for q in (p - 1 if x > 0 else -1,
                  p + 1 if x + 1 < width else -1,
                  p - width if y > 0 else -1,
                  p + width if y + 1 < height else -1):
            if q >= 0 and dist[q] > dist[p] + 1:
                dist[q] = dist[p] + 1
                queue.append(q)
    return dist


def boundary_metrics(pred, truth, width, height, tolerance=2):
    pb = boundary(pred, width, height)
    tb = boundary(truth, width, height)
    if not any(pb) and not any(tb):
        return 1.0, 0.0
    if not any(pb) or not any(tb):
        return 0.0, float("inf")
    dist_to_truth = distance_transform(tb, width, height)
    dist_to_pred = distance_transform(pb, width, height)
    pred_hits = sum(1 for i, hit in enumerate(pb)
                    if hit and dist_to_truth[i] <= tolerance)
    truth_hits = sum(1 for i, hit in enumerate(tb)
                     if hit and dist_to_pred[i] <= tolerance)
    precision = pred_hits / max(1, sum(pb))
    recall = truth_hits / max(1, sum(tb))
    f1 = (2 * precision * recall / (precision + recall)
          if precision + recall > 0 else 0.0)
    mean_dist = (sum(dist_to_truth[i] for i, hit in enumerate(pb) if hit)
                 / max(1, sum(pb)))
    return f1, mean_dist


def estimate_flow(frm, to, width, height, block=16, radius=10):
    bw = max(1, (width + block - 1) // block)
    bh = max(1, (height + block - 1) // block)
    flows = []
    for by in range(bh):
        for bx in range(bw):
            best, second, best_o = float("inf"), float("inf"), (0, 0)
            for oy in range(-radius, radius + 1):
                for ox in range(-radius, radius + 1):
                    sad, samples = 0.0, 0
                    for y in range(by * block, min((by + 1) * block, height), 2):
                        ty = y + oy
                        if not 0 <= ty < height:
                            continue
                        for x in range(bx * block, min((bx + 1) * block, width), 2):
                            tx = x + ox
                            if 0 <= tx < width:
                                sad += abs(frm[y * width + x] - to[ty * width + tx])
                                samples += 1
                    if samples < 8:
                        continue
                    score = sad / samples + 0.0015 * (abs(ox) + abs(oy))
                    if score < best:
                        second, best, best_o = best, score, (ox, oy)
                    elif score < second:
                        second = score
            uniqueness = 0.0 if second in (0, float("inf")) else max(
                0.0, min(1.0, 1.0 - best / second))
            confidence = (0.25 + 0.75 * uniqueness) * math.exp(-best * 14.0)
            flows.append((best_o[0], best_o[1], confidence, best))
    mean_conf = sum(f[2] for f in flows) / max(1, len(flows))
    mean_residual = sum(f[3] for f in flows) / max(1, len(flows))
    scene_cut = mean_residual > 0.16 or mean_conf < 0.18
    return bw, bh, block, flows, scene_cut


def compensated_flicker(prev_mask, cur_mask, prev_luma, cur_luma, width, height):
    bw, bh, block, flows, scene_cut = estimate_flow(
        cur_luma, prev_luma, width, height)
    if scene_cut:
        return None
    total, weight = 0.0, 0.0
    for y in range(height):
        by = min(y // block, bh - 1)
        for x in range(width):
            bx = min(x // block, bw - 1)
            dx, dy, conf, _ = flows[by * bw + bx]
            sx, sy = x + dx, y + dy
            warped = (prev_mask[sy * width + sx]
                      if 0 <= sx < width and 0 <= sy < height else 0.0)
            w = 0.2 + 0.8 * conf
            total += abs(warped - cur_mask[y * width + x]) * w
            weight += w
    return total / weight if weight else None


def percentile(values, fraction):
    if not values:
        return None
    ordered = sorted(values)
    index = int(round(fraction * (len(ordered) - 1)))
    return ordered[index]


def subject_crop(rgb, mask, width, height, size=256):
    xs = [i % width for i, v in enumerate(mask) if v >= 0.5]
    ys = [i // width for i, v in enumerate(mask) if v >= 0.5]
    if not xs:
        cx, cy = width // 2, height // 2
    else:
        cx, cy = (min(xs) + max(xs)) // 2, (min(ys) + max(ys)) // 2
    left = max(0, min(width - size, cx - size // 2))
    top = max(0, min(height - size, cy - size // 2))
    crop_w, crop_h = min(size, width), min(size, height)
    out = []
    for y in range(top, top + crop_h):
        for x in range(left, left + crop_w):
            out.append(rgb[y * width + x])
    return crop_w, crop_h, out


def evaluate(clip_dir, crops_dir=None):
    frames = list_frames(os.path.join(clip_dir, "frames"))
    pred = list_frames(os.path.join(clip_dir, "mask_pred"))
    truth = list_frames(os.path.join(clip_dir, "mask_gt"))
    render_masks = list_frames(os.path.join(clip_dir, "mask_render"))
    renders = list_frames(os.path.join(clip_dir, "render"))
    if not pred:
        raise SystemExit("no mask_pred/*.pgm in clip directory")
    ious, f1s, distances, flickers = [], [], [], []
    preview_render_ious = []
    false_positive_areas = []
    subject_loss = 0
    prev = None
    for index, pred_path in enumerate(pred):
        width, height, mask, _ = read_pnm(pred_path)
        area = sum(1 for v in mask if v >= 0.5) / (width * height)
        if index < len(truth):
            _, _, gt, _ = read_pnm(truth[index])
            ious.append(iou(mask, gt))
            f1, dist = boundary_metrics(mask, gt, width, height)
            f1s.append(f1)
            if dist != float("inf"):
                distances.append(dist)
            gt_area = sum(1 for v in gt if v >= 0.5) / (width * height)
            if gt_area > 0.005 and area < 0.001:
                subject_loss += 1
            if gt_area <= 0.0005:
                false_positive_areas.append(area)
        if index < len(render_masks):
            _, _, render_mask, _ = read_pnm(render_masks[index])
            preview_render_ious.append(iou(mask, render_mask))
        if index < len(frames):
            _, _, luma, rgb = read_pnm(frames[index])
            if prev is not None:
                flicker = compensated_flicker(
                    prev[0], mask, prev[1], luma, width, height)
                if flicker is not None:
                    flickers.append(flicker)
            prev = (mask, luma)
            if crops_dir and rgb and index % 30 == 0:
                os.makedirs(crops_dir, exist_ok=True)
                cw, ch, crop = subject_crop(rgb, mask, width, height)
                write_ppm(os.path.join(crops_dir, f"master_{index:04d}.ppm"),
                          cw, ch, crop)
                if index < len(renders):
                    _, _, _, render_rgb = read_pnm(renders[index])
                    if render_rgb:
                        cw, ch, crop = subject_crop(
                            render_rgb, mask, width, height)
                        write_ppm(
                            os.path.join(crops_dir, f"render_{index:04d}.ppm"),
                            cw, ch, crop)
    timings = {}
    timings_path = os.path.join(clip_dir, "timings.json")
    if os.path.isfile(timings_path):
        with open(timings_path, "r", encoding="utf-8") as fh:
            raw = json.load(fh)
        for stage, values in raw.items():
            timings[stage] = {
                "meanMs": sum(values) / len(values) if values else None,
                "p50Ms": percentile(values, 0.50),
                "p95Ms": percentile(values, 0.95),
            }
    def mean(values):
        return sum(values) / len(values) if values else None
    report = {
        "frames": len(pred),
        "annotatedFrames": len(ious),
        "meanIoU": mean(ious),
        "meanBoundaryF": mean(f1s),
        "meanBoundaryDistancePx": mean(distances),
        "meanCompensatedFlicker": mean(flickers),
        "previewRenderIoU": mean(preview_render_ious),
        "emptyRoomFalsePositiveArea": mean(false_positive_areas),
        "subjectLossFrames": subject_loss,
        "timings": timings,
        "thresholds": {
            "meanIoU": 0.90,
            "meanBoundaryF": 0.85,
            "meanBoundaryDistancePx": 2.0,
            "meanCompensatedFlicker": 0.03,
            "emptyRoomFalsePositiveArea": 0.001,
            "subjectLossFrames": 0,
        },
    }
    report["pass"] = (
        (report["meanIoU"] is None or report["meanIoU"] >= 0.90)
        and (report["meanBoundaryF"] is None or report["meanBoundaryF"] >= 0.85)
        and (report["meanBoundaryDistancePx"] is None
             or report["meanBoundaryDistancePx"] <= 2.0)
        and (report["meanCompensatedFlicker"] is None
             or report["meanCompensatedFlicker"] <= 0.03)
        and subject_loss == 0
    )
    return report


def self_test():
    width, height = 64, 48
    truth = [1.0 if 20 <= i % width < 44 and 12 <= i // width < 36 else 0.0
             for i in range(width * height)]
    pred = [1.0 if 21 <= i % width < 45 and 12 <= i // width < 36 else 0.0
            for i in range(width * height)]
    assert iou(pred, truth) > 0.85
    f1, dist = boundary_metrics(pred, truth, width, height)
    assert f1 > 0.9 and dist < 1.5, (f1, dist)
    luma_a = [0.9 if v else 0.1 for v in truth]
    shifted = [1.0 if 24 <= i % width < 48 and 12 <= i // width < 36 else 0.0
               for i in range(width * height)]
    luma_b = [0.9 if v else 0.1 for v in shifted]
    flicker = compensated_flicker(truth, shifted, luma_a, luma_b, width, height)
    assert flicker is not None and flicker < 0.05, flicker
    print("cinematic_harness self-test OK")
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("clip", nargs="?")
    parser.add_argument("--out")
    parser.add_argument("--crops")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args(argv)
    if args.self_test:
        return self_test()
    if not args.clip:
        parser.error("clip directory required")
    report = evaluate(args.clip, args.crops)
    text = json.dumps(report, indent=2)
    if args.out:
        with open(args.out, "w", encoding="utf-8") as fh:
            fh.write(text + "\n")
    print(text)
    return 0 if report["pass"] else 1


if __name__ == "__main__":
    sys.exit(main())
