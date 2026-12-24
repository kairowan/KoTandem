#!/usr/bin/env python3
"""Build the KoTandem GitHub Pages static site (docs portal, architecture gallery, online debugger, initializer)."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import shutil

ROOT = Path(__file__).resolve().parents[1]

DOC_ENTRIES: list[tuple[str, str, str, str]] = [
    # (doc_id, repo_relative_path, group, fallback_title)
    ("tutorials/01-quickstart.md", "docs/tutorials/01-quickstart.md", "实战教程（从零到上线）", "01 · 5 分钟跑通全栈应用"),
    ("tutorials/02-shared-contract.md", "docs/tutorials/02-shared-contract.md", "实战教程（从零到上线）", "02 · 只写一份契约"),
    ("tutorials/03-database-and-cache.md", "docs/tutorials/03-database-and-cache.md", "实战教程（从零到上线）", "03 · 三库持久化与 Redis"),
    ("tutorials/04-realtime-sync.md", "docs/tutorials/04-realtime-sync.md", "实战教程（从零到上线）", "04 · 实时订阅与多实例同步"),
    ("tutorials/05-mobile-offline.md", "docs/tutorials/05-mobile-offline.md", "实战教程（从零到上线）", "05 · 移动端离线优先与自动续期"),
    ("tutorials/06-production-ops.md", "docs/tutorials/06-production-ops.md", "实战教程（从零到上线）", "06 · 可观测性与无 JVM 部署"),
    ("guide/reference.md", "docs/guide/reference.md", "参考手册与总览", "完整技术参考手册"),
    ("kotandem-cli/README.md", "kotandem-cli/README.md", "参考手册与总览", "KoTandem CLI 手册"),
    ("samples/README.md", "samples/README.md", "参考手册与总览", "接入示例导览"),
    ("engineering/roadmap-status.md", "docs/engineering/roadmap-status.md", "参考手册与总览", "路线图实现状态"),
    ("README.md", "README.md", "参考手册与总览", "项目首页 README"),
    ("docs/README.md", "docs/README.md", "参考手册与总览", "文档总目录"),
    ("architecture/README.md", "docs/architecture/README.md", "架构与工程规范", "目标架构图册说明"),
    ("engineering/README.md", "docs/engineering/README.md", "架构与工程规范", "工程架构与分层规范"),
    ("engineering/coding.md", "docs/engineering/coding.md", "架构与工程规范", "强制代码与分包规范"),
    ("examples/engineering/README.md", "examples/engineering/README.md", "架构与工程规范", "独立工程验证示例"),
    ("engineering/framework-capabilities.md", "docs/engineering/framework-capabilities.md", "框架专题指南", "框架通用能力"),
    ("engineering/routing-and-responses.md", "docs/engineering/routing-and-responses.md", "框架专题指南", "路由分组与响应格式"),
    ("engineering/business-errors.md", "docs/engineering/business-errors.md", "框架专题指南", "业务错误"),
    ("engineering/api-lifecycle.md", "docs/engineering/api-lifecycle.md", "框架专题指南", "API 生命周期"),
    ("engineering/database-adapters.md", "docs/engineering/database-adapters.md", "框架专题指南", "数据库方言与适配器"),
    ("engineering/declarative.md", "docs/engineering/declarative.md", "框架专题指南", "声明式业务开发"),
    ("engineering/audit-storage.md", "docs/engineering/audit-storage.md", "框架专题指南", "文件审计存储"),
    ("engineering/offline-operations.md", "docs/engineering/offline-operations.md", "框架专题指南", "离线业务与运维"),
    ("engineering/testing.md", "docs/engineering/testing.md", "框架专题指南", "测试服务助手"),
    ("kotandem-core/README.md", "kotandem-core/README.md", "核心模块说明", "kotandem-core"),
    ("kotandem-contract/README.md", "kotandem-contract/README.md", "核心模块说明", "kotandem-contract"),
    ("kotandem-server/README.md", "kotandem-server/README.md", "核心模块说明", "kotandem-server"),
    ("kotandem-client/README.md", "kotandem-client/README.md", "核心模块说明", "kotandem-client"),
    ("kotandem-data/README.md", "kotandem-data/README.md", "核心模块说明", "kotandem-data"),
    ("kotandem-file/README.md", "kotandem-file/README.md", "核心模块说明", "kotandem-file"),
    ("kotandem-offline/README.md", "kotandem-offline/README.md", "核心模块说明", "kotandem-offline"),
    ("kotandem-offline-room/README.md", "kotandem-offline-room/README.md", "核心模块说明", "kotandem-offline-room"),
    ("kotandem-monitoring/README.md", "kotandem-monitoring/README.md", "核心模块说明", "kotandem-monitoring"),
    ("kotandem-gradle-plugin/README.md", "kotandem-gradle-plugin/README.md", "核心模块说明", "kotandem-gradle-plugin"),
    ("kotandem-codegen/README.md", "kotandem-codegen/README.md", "核心模块说明", "kotandem-codegen"),
    ("release/README.md", "docs/release/README.md", "发布与部署", "Maven 构件与 BOM"),
    ("deploy/README.md", "deploy/README.md", "发布与部署", "原生发布包与部署"),
]


def extract_title(markdown: str, fallback: str) -> str:
    for line in markdown.splitlines():
        match = re.match(r"^#\s+(.+)$", line.strip())
        if match:
            return match.group(1).strip()
    return fallback


def extract_summary(markdown: str) -> str:
    for line in markdown.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith(("#", "<", "|", ">", "```", "-", "*")):
            continue
        return stripped[:180]
    return ""


def build_site(out_dir: Path) -> None:
    if out_dir.exists():
        shutil.rmtree(out_dir)
    shutil.copytree(ROOT / "site", out_dir)

    # Copy banner SVG and hero illustration
    banner_src = ROOT / "docs/assets/banner.svg"
    assert banner_src.is_file(), f"Missing {banner_src}"
    shutil.copy2(banner_src, out_dir / "assets/banner.svg")
    hero_src = ROOT / "docs/assets/hero.jpg"
    assert hero_src.is_file(), f"Missing {hero_src}"
    shutil.copy2(hero_src, out_dir / "assets/hero.jpg")

    # Copy architecture and engineering SVG diagrams
    for subdir in ("architecture", "engineering"):
        src_dir = ROOT / "docs" / subdir
        dst_dir = out_dir / "assets/diagrams" / subdir
        dst_dir.mkdir(parents=True, exist_ok=True)
        svgs = sorted(src_dir.glob("*.svg"))
        assert svgs, f"No SVG diagrams found in {src_dir}"
        for svg in svgs:
            shutil.copy2(svg, dst_dir / svg.name)

    # Copy sample contract manifest for the online debugger
    contract_src = ROOT / "samples/user-contract/contract.json"
    assert contract_src.is_file(), f"Missing {contract_src}"
    shutil.copy2(contract_src, out_dir / "debugger/contract.json")

    # Bundle all Markdown documents and generate docs/manifest.json
    content_root = out_dir / "docs/content"
    manifest: list[dict[str, str]] = []
    for doc_id, repo_rel, group, fallback_title in DOC_ENTRIES:
        src = ROOT / repo_rel
        if not src.is_file():
            raise FileNotFoundError(f"Missing documentation source: {repo_rel}")
        text = src.read_text(encoding="utf-8")
        dst = content_root / doc_id
        dst.parent.mkdir(parents=True, exist_ok=True)
        dst.write_text(text, encoding="utf-8")
        manifest.append(
            {
                "id": doc_id,
                "repoPath": repo_rel,
                "contentPath": doc_id,
                "group": group,
                "title": extract_title(text, fallback_title),
                "summary": extract_summary(text),
            }
        )

    (out_dir / "docs/manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )

    # Ensure GitHub Pages serves static files without Jekyll processing
    (out_dir / ".nojekyll").write_text("", encoding="utf-8")
    print(f"Built KoTandem GitHub Pages site at {out_dir} ({len(manifest)} docs bundled)")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=ROOT / "build/site")
    args = parser.parse_args()
    build_site(args.out.resolve())


if __name__ == "__main__":
    main()
