"""Guard project navigation and adopted routes without consulting remotes or Git history."""

from pathlib import Path
import re
import unittest

from tools.check_docs import anchors, links, prose


ROOT = Path(__file__).resolve().parents[2]


def read(name):
    return (ROOT / name).read_text(encoding="utf-8")


def destinations(name):
    return {url.partition("#")[0] for _, url in links(read(name))}


class DocumentationEntriesTest(unittest.TestCase):
    def test_public_entry_points_survive_reorganization(self):
        for name, expected in {
            "README.md": {"dayforge", "开始开发", "设计与接口"},
            "docs/DESIGN.md": {"状态反馈和可访问性"},
            "docs/DEVELOPMENT.md": {"本地工具发现"},
            "docs/TESTING.md": {
                "按风险选择验证范围2026-10-07-用户决策",
                "性能与功能分开判定",
                "mi-6-伙伴四档实屏对照",
                "显式固定分片补充验证",
                "第三固定分片收尾及指定用例容量2026-10-14",
            },
        }.items():
            with self.subTest(document=name):
                self.assertEqual(set(), expected - anchors(read(name)))

    def test_guides_are_reachable_from_home(self):
        self.assertIn("docs/README.md", destinations("README.md"))
        topics = {path.name for path in (ROOT / "docs").glob("*.md")} - {"README.md"}
        self.assertEqual(set(), (topics | {"reviews/README.md"}) - destinations("docs/README.md"))
        guides = {"android", "backend", "integration", "recovery", "appearance",
                  "companion", "manual", "rounds", "storage"}
        required = {f"testing/{topic}.md" for topic in guides}
        self.assertEqual(set(), required - destinations("docs/TESTING.md"))

    def test_agent_guides_connect_to_the_same_policies(self):
        index = destinations("docs/README.md")
        for path in ("AGENTS.md", "android/AGENTS.md", "backend/AGENTS.md"):
            with self.subTest(path=path):
                self.assertIn("../" + path, index)
                text = "\n".join(line for _, line in prose(read(path)))
                self.assertIn("docs/TESTING.md" if path == "AGENTS.md" else "../docs/TESTING.md", text)
        self.assertIn("docs/DEVELOPMENT.md", destinations("AGENTS.md"))

    def test_adopted_routes_and_release_sources_are_explicit(self):
        # This is the repository's adoption scope, never a copy of an upstream manifest.
        entry = "\n".join(line for _, line in prose(read("AGENTS.md")))
        origin = "https://raw.githubusercontent.com/XiaTian-X/GuiXia/"
        self.assertEqual(1, entry.count(origin + "main/latest/manifest.json"))
        self.assertEqual(1, entry.count(origin + "{source_commit}/{path}"))
        self.assertIn("`1.x`", entry)
        paths = re.findall(r"^\| +[^|\s][^|\n]*\| +`(docs/[^|`]+\.md)` +\| *$", entry, re.M)
        expected = (
            "development-workflow", "templates/change-brief", "agent-collaboration",
            "git-workflow", "project-readme", "project-naming", "project-versioning",
            "personal-attribution", "project-standard", "skill-maintenance", "adoption",
        )
        self.assertCountEqual(paths, [f"docs/{name}.md" for name in expected])
