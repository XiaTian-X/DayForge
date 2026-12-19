"""Compare current database documentation with source metadata without loading either app."""

import ast
import json
from pathlib import Path
import re
import unittest

from tools.check_docs import prose


ROOT = Path(__file__).resolve().parents[2]
ROOM_NUMBER = r"Room\s+v(\d+)(?![\d.])"
ROOM = ("当前生产架构", ROOM_NUMBER)
ICONS = ("账户图标库与素材传输", ROOM_NUMBER)
ALEMBIC = ("数据库升级", r"Alembic\s*头(?:为|[：:])?\s*`([\w-]+)`")


def migration_heads(files):
    revisions = set()
    parents = set()
    for path in files:
        fields = {}
        for node in ast.parse(path.read_text(), filename=str(path)).body:
            if isinstance(node, ast.AnnAssign):
                target = node.target
            elif isinstance(node, ast.Assign) and len(node.targets) == 1:
                target = node.targets[0]
            else:
                continue
            if isinstance(target, ast.Name) and target.id in ("revision", "down_revision"):
                if target.id in fields:
                    raise ValueError(f"{path} repeats {target.id}")
                fields[target.id] = ast.literal_eval(node.value)
        if fields.keys() != {"revision", "down_revision"} or fields["revision"] in revisions:
            raise ValueError(f"Missing or duplicate migration identity in {path}")
        revisions.add(fields["revision"])
        parent = fields["down_revision"]
        if parent is not None:
            parents.update((parent,) if isinstance(parent, str) else parent)
    if parents - revisions:
        raise ValueError(f"Missing migration predecessors: {parents - revisions}")
    return revisions - parents


class DocumentationVersionsTest(unittest.TestCase):
    def assert_current_version(self, text, declaration, expected):
        title, pattern = declaration
        visible = "\n".join(line for _, line in prose(text))
        sections = re.findall(
            rf"^## +{re.escape(title)} *\n(.*?)(?=^#{{1,6}} +|\Z)", visible, re.M | re.S,
        )
        self.assertEqual(1, len(sections), f"Expected one current section {title}")
        self.assertEqual([str(expected)], re.findall(pattern, sections[0]), title)

    def room_version(self, name):
        app = ROOT / "android/app"
        path = app / "src/main/java" / (name.replace(".", "/") + ".kt")
        source = path.read_text()
        source = re.sub(r"/\*.*?\*/|//[^\n]*", "", source, flags=re.S)
        annotations = re.findall(r"^@Database\s*\((.*?)^\)", source, re.M | re.S)
        self.assertEqual(1, len(annotations), f"Expected one @Database in {path}")
        versions = re.findall(r"\bversion\s*=\s*(\d+)\s*(?=,|$)", annotations[0])
        self.assertEqual(1, len(versions), "Expected an explicit Room version")
        version = int(versions[0])
        schema = app / "schemas" / name / f"{version}.json"
        self.assertEqual(version, json.loads(schema.read_text())["database"]["version"])
        return version

    def test_room_documentation_matches_each_database_and_exported_schema(self):
        for name, document, declaration in (
            ("com.dayforge.data.local.HabitDatabase", "docs/ARCHITECTURE.md", ROOM),
            ("com.dayforge.data.appearance.AccountIconDatabase", "docs/testing/appearance.md", ICONS),
        ):
            with self.subTest(database=name):
                self.assert_current_version(
                    (ROOT / document).read_text(), declaration, self.room_version(name),
                )

    def test_deployment_matches_the_only_alembic_head(self):
        folder = ROOT / "backend/alembic/versions"
        heads = migration_heads(p for p in folder.glob("*.py") if p.name != "__init__.py")
        self.assertEqual(1, len(heads), f"Expected one Alembic head, got {heads}")
        self.assert_current_version((ROOT / "docs/DEPLOYMENT.md").read_text(), ALEMBIC, next(iter(heads)))

    def test_history_cannot_hide_stale_or_ambiguous_versions(self):
        for declaration, label in ((ROOM, "Room v{}"), (ALEMBIC, "Alembic 头为 `{}`")):
            stale, current = label.format("1"), label.format("2")
            for row in (stale, stale + " " + current, "<!-- " + current + " -->"):
                text = f"## {declaration[0]}\n{row}\n## 历史记录\n{current}"
                with self.subTest(row=row), self.assertRaises(AssertionError):
                    self.assert_current_version(text, declaration, "2")
