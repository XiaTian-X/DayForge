from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.check_docs import anchors, check


class DocumentationLinksTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        subprocess.run(["git", "init", "--quiet"], cwd=self.root, check=True)

    def write(self, name, text):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")

    def test_old_deployment_and_timer_fragments_fail_after_heading_changes(self):
        deployment = "DEPLOYMENT.md#v5-空基线只读预检不授权启用"
        timer = "designs/2026-12-06-protocol5-first-release.md#原手机收到他机计时终局时的恢复方案"
        self.write("docs/DEPLOYMENT.md", "## 数据库升级")
        self.write("docs/" + timer.split("#")[0], "### 原手机收到他机计时终局时的恢复方案")
        self.write("docs/APPEARANCE_CONTRACT.md", f"## 资料\n[部署预检]({deployment})")
        self.write("docs/SYNC_PROTOCOL.md", f"[旧控制端恢复边界]({timer}待确认)")
        self.assertEqual(check(self.root), [
            f"docs/APPEARANCE_CONTRACT.md:2: missing anchor {deployment}",
            f"docs/SYNC_PROTOCOL.md:1: missing anchor {timer}待确认",
        ])
        self.write("docs/APPEARANCE_CONTRACT.md", "[部署说明](DEPLOYMENT.md#数据库升级)")
        self.write("docs/SYNC_PROTOCOL.md", f"[旧控制端恢复边界]({timer})")
        self.assertEqual(check(self.root), [])

    def test_heading_ids_and_explicit_anchors(self):
        text = """# 2.1 [Android](android/) 与 `Room`（v5）
## 使用说明 ##
## 使用说明
<a name="old"></a> <a id='new'></a>
本地设置
========
"""
        self.assertEqual(anchors(text), {
            "21-android-与-roomv5", "使用说明", "使用说明-1", "old", "new", "本地设置",
        })

    def test_untracked_markdown_images_and_links_resolve_from_source(self):
        self.write("README.md", '# 目录\n[页内](#目录) [说明](docs/Guide%201.md#api)\n'
                  '[图片][logo]\n[logo]: docs/logo.png "Logo"\n[目录](docs/)')
        self.write("docs/Guide 1.md", '## API\n![示例](logo.png "示意图")\n'
                   '[返回](../README.md#%E7%9B%AE%E5%BD%95) [本页](<Guide 1.md#api>)')
        self.write("docs/logo.png", "")
        self.write("android/AGENTS.md", "[源码](../tools/demo.py#L1)")
        self.write("tools/demo.py", "pass")
        self.assertEqual(check(self.root), [])

    def test_reports_all_missing_destinations_and_local_fragments(self):
        self.write("backend/AGENTS.md", "[missing](wrong.md)\n[bad](#absent)")
        self.write("contracts/next/README.md", '![示例](missing.png)\n<img src="picture.png">')
        self.assertEqual(check(self.root), [
            "backend/AGENTS.md:1: missing target wrong.md",
            "backend/AGENTS.md:2: missing anchor #absent",
            "contracts/next/README.md:1: missing target missing.png",
            "contracts/next/README.md:2: missing target picture.png",
        ])

    def test_linked_images_and_bad_utf8_report_the_original_target(self):
        self.write("README.md", "[![image](art.png)](guide.md)\n[坏编码](doc.md#%FF)")
        self.assertEqual(check(self.root), [
            "README.md:1: missing target guide.md",
            "README.md:1: missing target art.png",
            "README.md:2: invalid link doc.md#%FF",
        ])

    def test_local_artifacts_cannot_satisfy_repository_links(self):
        self.write(".gitignore", "build/\n")
        self.write("build/preview.png", "")
        self.write("docs/index.md", "![preview](../build/preview.png)\n[outside](../../notes.md)")
        self.assertEqual(check(self.root), [
            "docs/index.md:1: missing target ../build/preview.png",
            "docs/index.md:2: missing target ../../notes.md",
        ])

    def test_code_comments_external_and_ignored_material_are_excluded(self):
        self.write(".gitignore", "**/build/\n/backend/data/\nprivate.md\n")
        for name in ("android/build/report.md", "backend/data/sample.md", "docs/private.md"):
            self.write(name, "[ignored](missing.md)")
        self.write("README.md", """[site](https://example.org/x#section) [image](//example.org/y)
[mail](mailto:test@example.org) `[example](fake.md)` `<!--`
<!-- [hidden](fake.md)
## hidden -->
~~~~markdown
## hidden
~~~~
````md
```
<!-- [example](fake.md)
````
    ![example](fake.png)
[real](#hidden)
""")
        self.assertEqual(check(self.root), ["README.md:13: missing anchor #hidden"])
