#!/usr/bin/env python3
"""把中文韵律模型打成手机可下载、可导入的 zip。

正式应用的 release 里和安装包、角色包放在一起。fp16 包文件名固定是 prosody.zip，
根目录只有：

    manifest.json
    model_fp16.onnx

fp32 包文件名是 prosody-fp32.zip，根目录只有：

    manifest.json
    model_fp32.onnx

int8 包文件名是 prosody-int8.zip，根目录只有：

    manifest.json
    model_int8.onnx
"""

from __future__ import annotations

import argparse
import json
import zipfile
from pathlib import Path

FORMAT = 1
PACK_ID = "prosody"
PACK_NAME = "韵律模型"
FP16_FILE = "model_fp16.onnx"
FP16_BYTES = 599_034_176
FP32_FILE = "model_fp32.onnx"
FP32_BYTES = 1_197_471_083
INT8_FILE = "model_int8.onnx"
INT8_BYTES = 300_826_129


def main() -> None:
    parser = argparse.ArgumentParser(description="打包或检查安卓韵律包")
    sub = parser.add_subparsers(dest="command", required=True)

    pack = sub.add_parser("pack", help="把 model_fp16.onnx、model_fp32.onnx 或 model_int8.onnx 打成韵律包")
    pack.add_argument("--model", type=Path, required=True)
    pack.add_argument("--output", type=Path, required=True)

    check = sub.add_parser("check", help="检查韵律包")
    check.add_argument("zip", type=Path)

    args = parser.parse_args()
    if args.command == "pack":
        pack_model(args.model, args.output)
    else:
        check_zip(args.zip)


def kind(model: Path) -> tuple[str, int]:
    size = model.stat().st_size
    if model.name == INT8_FILE or size == INT8_BYTES:
        return INT8_FILE, INT8_BYTES
    if model.name == FP32_FILE or size == FP32_BYTES:
        return FP32_FILE, FP32_BYTES
    return FP16_FILE, FP16_BYTES


def pack_model(model: Path, output: Path) -> None:
    file_name, expected = kind(model)
    if model.stat().st_size != expected:
        raise SystemExit(f"{model} 大小是 {model.stat().st_size}，应为 {expected}")
    output.parent.mkdir(parents=True, exist_ok=True)
    manifest = {
        "format": FORMAT,
        "id": PACK_ID,
        "name": PACK_NAME,
        "file": file_name,
        "size": expected,
    }
    payload = json.dumps(manifest, ensure_ascii=False, indent=2) + "\n"
    with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_STORED) as archive:
        archive.writestr("manifest.json", payload.encode("utf-8"))
        archive.write(model, file_name)
    check_zip(output)


def check_zip(path: Path) -> None:
    with zipfile.ZipFile(path) as archive:
        names = set(archive.namelist())
        manifest = json.loads(archive.read("manifest.json"))
        file_name = manifest.get("file")
        if file_name not in {FP16_FILE, FP32_FILE, INT8_FILE} or names != {"manifest.json", file_name}:
            raise SystemExit(f"韵律包里的文件不对：{sorted(names)}")
        info = archive.getinfo(file_name)
    expected_size = {FP32_FILE: FP32_BYTES, INT8_FILE: INT8_BYTES}.get(file_name, FP16_BYTES)
    expected = {
        "format": FORMAT,
        "id": PACK_ID,
        "name": PACK_NAME,
        "file": file_name,
        "size": expected_size,
    }
    if manifest != expected:
        raise SystemExit(f"manifest 不对：{manifest}")
    if info.file_size != expected_size:
        raise SystemExit(f"{file_name} 大小是 {info.file_size}，应为 {expected_size}")
    print(f"ok {path} {path.stat().st_size} bytes")


if __name__ == "__main__":
    main()
