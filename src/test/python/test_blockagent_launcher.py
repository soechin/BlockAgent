import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import tomllib
import unittest


ROOT = Path(__file__).resolve().parents[3]
LOADER = importlib.machinery.SourceFileLoader("blockagent_launcher", str(ROOT / "bin/blockagent"))
SPEC = importlib.util.spec_from_loader(LOADER.name, LOADER)
launcher = importlib.util.module_from_spec(SPEC)
LOADER.exec_module(launcher)


class LauncherConfigTest(unittest.TestCase):
    def setUp(self):
        self.models = launcher.load_models()

    def test_loads_repo_models_and_parses_specs(self):
        self.assertEqual(("claude", "claude-haiku-5-5"), launcher.parse_spec("haiku", self.models))
        self.assertEqual(("codex", "gpt-6.2-sol"), launcher.parse_spec("sol", self.models))
        expected_claude = launcher.default_model_for_cli("claude", self.models)
        expected_codex = launcher.default_model_for_cli("codex", self.models)
        self.assertEqual(expected_claude, launcher.resolve_player_for_cli("claude", "", self.models))
        self.assertEqual(expected_codex, launcher.resolve_player_for_cli("codex", "", self.models))
        self.assertEqual(("codex", "gpt-6.2-sol"), launcher.parse_spec("codex:gpt-6.2-sol", self.models))
        self.assertEqual(("claude", "claude-opus-5"), launcher.parse_spec("claude-opus-5", self.models, default_cli="claude"))
        self.assertEqual(("", ""), launcher.parse_spec("none", self.models, default_cli="claude", allow_none=True))
        self.assertEqual(("", ""), launcher.parse_spec("", self.models, default_cli="claude", allow_none=True))

    def test_rejects_invalid_specs(self):
        for bad in ("", "claude", "codex", "unknown-model", "gemini:x", "claude:bad model", "codex:" + "a" * 101):
            with self.assertRaises(launcher.ConfigError):
                launcher.parse_spec(bad, self.models)
        with self.assertRaises(launcher.ConfigError):
            launcher.resolve_player_for_cli("claude", "sol", self.models)
        with self.assertRaises(launcher.ConfigError):
            launcher.resolve_player_for_cli("codex", "haiku", self.models)

    def test_models_file_rejects_missing_cli_or_bad_alias(self):
        with tempfile.TemporaryDirectory() as tmp:
            missing_codex = Path(tmp, "missing-codex.json")
            missing_codex.write_text(json.dumps({
                "player": "haiku",
                "aliases": {"haiku": "claude:claude-haiku-5-5"},
            }), encoding="utf-8")
            with self.assertRaises(launcher.ConfigError):
                launcher.load_models(missing_codex)

            bad_alias = Path(tmp, "bad-alias.json")
            bad_alias.write_text(json.dumps({
                "player": "haiku",
                "aliases": {"haiku": "claude-haiku-5-5", "terra": "codex:gpt-6.1-terra"},
            }), encoding="utf-8")
            with self.assertRaises(launcher.ConfigError):
                launcher.load_models(bad_alias)

    def test_local_models_overlay_defaults(self):
        with tempfile.TemporaryDirectory() as tmp:
            missing = Path(tmp, "missing.json")
            self.assertEqual(self.models, launcher.load_models(local_path=missing))

            local = Path(tmp, "models.json")
            local.write_text(json.dumps({
                "player": "sol",
                "planner": "",
                "aliases": {"mini": "codex:gpt-mini", "haiku": "claude:claude-haiku-6"},
            }), encoding="utf-8")
            merged = launcher.load_models(local_path=local)
            self.assertEqual("sol", merged["player"])
            self.assertEqual("", merged["planner"])
            self.assertEqual("codex:gpt-mini", merged["aliases"]["mini"])
            self.assertEqual("claude:claude-haiku-6", merged["aliases"]["haiku"])
            self.assertEqual(self.models["aliases"]["terra"], merged["aliases"]["terra"])

            for bad_content in ("{not json", "[]", json.dumps({"unknown": "x"}),
                                json.dumps({"aliases": []}), json.dumps({"player": "nope"})):
                local.write_text(bad_content, encoding="utf-8")
                with self.assertRaises(launcher.ConfigError):
                    launcher.load_models(local_path=local)

    def test_user_config_validation(self):
        with tempfile.TemporaryDirectory() as tmp:
            missing = Path(tmp, "missing.json")
            self.assertEqual({}, launcher.load_user_config(missing))

            valid = Path(tmp, "cli.json")
            valid.write_text(json.dumps({"player": "haiku", "planner": "sol"}), encoding="utf-8")
            self.assertEqual({"player": "haiku", "planner": "sol"}, launcher.load_user_config(valid))

            for bad_content in ("{not json", "[]", json.dumps({"unknown": "x"}), json.dumps({"player": 123})):
                bad = Path(tmp, "bad.json")
                bad.write_text(bad_content, encoding="utf-8")
                with self.assertRaises(launcher.ConfigError):
                    launcher.load_user_config(bad)

    def test_precedence_cli_over_env_over_user_over_repo(self):
        repo_models = {
            "player": "haiku",
            "planner": "",
            "aliases": dict(self.models["aliases"]),
        }
        user_cfg = {"player": "haiku", "planner": "sol"}
        # 0) 只靠專案設定檔
        opts = launcher.parse_args([])
        self.assertEqual(("claude", "claude-haiku-5-5", "", ""),
                         launcher.resolve_launch(opts, {}, repo_models, {}))
        # 1) 只靠個人設定檔
        self.assertEqual(("claude", "claude-haiku-5-5", "codex", "gpt-6.2-sol"),
                         launcher.resolve_launch(opts, {}, repo_models, user_cfg))
        # 2) 環境變數蓋過個人設定檔
        env = {"BLOCKAGENT_PLAYER": "terra", "BLOCKAGENT_PLANNER": "sonnet"}
        self.assertEqual(("codex", "gpt-6.1-terra", "claude", "claude-sonnet-5-5"),
                         launcher.resolve_launch(opts, env, repo_models, user_cfg))
        # 3) 命令列參數蓋過環境變數，包含 --planner none 關閉規劃
        cli_opts = launcher.parse_args(["--player", "haiku", "--planner", "none"])
        self.assertEqual(("claude", "claude-haiku-5-5", "", ""),
                         launcher.resolve_launch(cli_opts, env, repo_models, user_cfg))
        # 4) 舊環境變數向下相容
        legacy_env = {"BLOCKAGENT_CLAUDE_MODEL": "claude-sonnet-5-5", "BLOCKAGENT_PLANNER_MODEL": "sol"}
        self.assertEqual(("claude", "claude-sonnet-5-5", "codex", "gpt-6.2-sol"),
                         launcher.resolve_launch(opts, legacy_env, repo_models, {}))

    def test_dry_run_cross_cli_claude_player_with_codex_planner(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp, "ba-home")
            home.mkdir()
            (home / "runtime.json").write_text(
                json.dumps({"port": 48800, "token": "a" * 64, "plan_token": "b" * 64, "pid": os.getpid()}),
                encoding="utf-8",
            )
            cfg = Path(tmp, "cli.json")
            cfg.write_text(json.dumps({"player": "haiku", "planner": "sol"}), encoding="utf-8")
            env = {
                "PATH": os.environ.get("PATH", ""),
                "HOME": tmp,
                "BLOCKAGENT_HOME": str(home),
                "BLOCKAGENT_CLI_CONFIG": str(cfg),
            }
            res = subprocess.run([str(ROOT / "bin/blockagent"), "--dry-run"], capture_output=True, text=True, env=env)
            self.assertEqual(0, res.returncode, res.stderr + res.stdout)
            self.assertIn("player=claude:claude-haiku-5-5 planner=codex:gpt-6.2-sol", res.stdout)
            self.assertIn("CLAUDE_AUTOCOMPACT_PCT_OVERRIDE=8", res.stdout)
            self.assertIn("ENABLE_TOOL_SEARCH=false", res.stdout)
            self.assertIn("CLAUDE_CODE_DISABLE_AUTO_MEMORY=1", res.stdout)
            self.assertIn("CLAUDE_CODE_AUTO_CONNECT_IDE=false", res.stdout)
            settings = json.loads((home / "claude" / "settings.json").read_text(encoding="utf-8"))
            self.assertEqual("Traditional Chinese", settings["language"])
            self.assertEqual("default", settings["viewMode"])
            self.assertIs(False, settings["autoMemoryEnabled"])
            session_hooks = settings["hooks"]["SessionStart"]
            self.assertEqual("compact", session_hooks[0]["matcher"])
            self.assertIn("compact-hook", session_hooks[0]["hooks"][0]["command"])
            mcp = json.loads((home / "claude" / "mcp.json").read_text(encoding="utf-8"))
            self.assertTrue(mcp["mcpServers"]["blockagent"]["alwaysLoad"])
            planner_cfg = mcp["mcpServers"]["planner"]
            self.assertTrue(planner_cfg["alwaysLoad"])
            self.assertEqual(["-I", str(ROOT / "bin/blockagent-planner"), "codex", "gpt-6.2-sol", "48800"],
                             planner_cfg["args"])
            self.assertEqual(str(home / "codex-home"), planner_cfg["env"]["CODEX_HOME"])
            self.assertEqual("b" * 64, planner_cfg["env"]["BLOCKAGENT_PLAN_TOKEN"])
            self.assertNotIn("BLOCKAGENT_HOME", planner_cfg["env"])

            # --planner none 覆蓋個人設定檔，並可覆寫自動壓縮百分比；記憶與 IDE 的開關不吃使用者環境裡的值
            res_none = subprocess.run([str(ROOT / "bin/blockagent"), "--planner", "none", "--dry-run"],
                                      capture_output=True, text=True,
                                      env=dict(env, CLAUDE_AUTOCOMPACT_PCT_OVERRIDE="12",
                                               CLAUDE_CODE_DISABLE_AUTO_MEMORY="0",
                                               CLAUDE_CODE_AUTO_CONNECT_IDE="true"))
            self.assertEqual(0, res_none.returncode, res_none.stderr + res_none.stdout)
            self.assertIn("player=claude:claude-haiku-5-5 planner=none", res_none.stdout)
            self.assertIn("CLAUDE_AUTOCOMPACT_PCT_OVERRIDE=12", res_none.stdout)
            self.assertIn("CLAUDE_CODE_DISABLE_AUTO_MEMORY=1", res_none.stdout)
            self.assertIn("CLAUDE_CODE_AUTO_CONNECT_IDE=false", res_none.stdout)
            mcp_none = json.loads((home / "claude" / "mcp.json").read_text(encoding="utf-8"))
            self.assertNotIn("planner", mcp_none["mcpServers"])

    def test_dry_run_tester_appends_prompt(self):
        tester = "'--append-system-prompt-file' '" + str(ROOT / "bin/../prompts/tester.md") + "'"
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp, "ba-home")
            home.mkdir()
            (home / "runtime.json").write_text(
                json.dumps({"port": 48800, "token": "a" * 64, "plan_token": "b" * 64, "pid": os.getpid()}),
                encoding="utf-8",
            )
            env = {
                "PATH": os.environ.get("PATH", ""),
                "HOME": tmp,
                "BLOCKAGENT_HOME": str(home),
                "BLOCKAGENT_CLI_CONFIG": str(Path(tmp, "missing.json")),
            }
            base = [str(ROOT / "bin/blockagent"), "--player", "haiku", "--planner", "none"]
            res = subprocess.run(base + ["--dry-run"], capture_output=True, text=True, env=env)
            self.assertEqual(0, res.returncode, res.stderr + res.stdout)
            self.assertIn("player=claude:claude-haiku-5-5 planner=none\n", res.stdout)
            self.assertNotIn("--append-system-prompt-file", res.stdout)

            res_tester = subprocess.run(base + ["--tester", "--dry-run"], capture_output=True, text=True, env=env)
            self.assertEqual(0, res_tester.returncode, res_tester.stderr + res_tester.stdout)
            self.assertIn("player=claude:claude-haiku-5-5 planner=none tester=on", res_tester.stdout)
            exec_line = next(line for line in res_tester.stdout.splitlines() if line.startswith("exec "))
            self.assertIn("'--system-prompt-file' '" + str(ROOT / "bin/../prompts/how-to-play.md") + "'", exec_line)
            self.assertIn(tester, exec_line)
            # 附加提示詞不改隔離設定
            for arg in ("'--tools' ''", "'--strict-mcp-config'", "'--setting-sources' ''", "'--permission-mode' 'dontAsk'"):
                self.assertIn(arg, exec_line)
            self.assertIn("CLAUDE_CODE_DISABLE_AUTO_MEMORY=1", res_tester.stdout)
            self.assertIn("CLAUDE_CODE_AUTO_CONNECT_IDE=false", res_tester.stdout)

    def test_launch_scripts_reject_unknown_args(self):
        for script in ("blockagent-claude", "blockagent-codex"):
            with tempfile.TemporaryDirectory() as tmp:
                env = {"PATH": os.environ.get("PATH", ""), "HOME": tmp, "BLOCKAGENT_HOME": tmp}
                # 沒擋下時腳本會等遊戲的 runtime.json(最久 10 分鐘)，所以設逾時
                res = subprocess.run([str(ROOT / "bin" / script), "--teser", "--dry-run"], capture_output=True, text=True,
                                     env=env, timeout=30)
                self.assertEqual(1, res.returncode, res.stderr + res.stdout)
                self.assertIn("不認識的參數：--teser", res.stderr)

    def test_compact_hook_outputs_valid_session_start_json(self):
        res = subprocess.run([str(ROOT / "bin/compact-hook")], capture_output=True, text=True)
        self.assertEqual(0, res.returncode, res.stderr)
        payload = json.loads(res.stdout)
        hook_out = payload["hookSpecificOutput"]
        self.assertEqual("SessionStart", hook_out["hookEventName"])
        self.assertIn("繁體中文", hook_out["additionalContext"])
        self.assertIn("memory_read", hook_out["additionalContext"])
        self.assertIn("memory_write", hook_out["additionalContext"])
        self.assertIn("plan", hook_out["additionalContext"])

    def test_codex_config_supports_claude_planner(self):
        with tempfile.TemporaryDirectory() as tmp:
            env = {
                "PATH": os.environ.get("PATH", ""),
                "BLOCKAGENT_HOME": tmp,
                "BLOCKAGENT_PLAN_TOKEN": "b" * 64,
                "BLOCKAGENT_PLANNER_MODEL": "sonnet",
                "PROMPT_FILE": str(ROOT / "prompts/how-to-play.md"),
            }
            res = subprocess.run([str(ROOT / "bin/codex-config"), "48800"], capture_output=True, text=True, env=env)
            self.assertEqual(0, res.returncode, res.stderr + res.stdout)
            self.assertIn('model           = "gpt-6.1-terra"', res.stdout)
            self.assertIn('"claude", "claude-sonnet-5-5", "48800"', res.stdout)
            self.assertIn('env_vars = ["BLOCKAGENT_HOME", "BLOCKAGENT_PLAN_TOKEN"]', res.stdout)
            self.assertIn("mcp__planner__request_plan", res.stdout)

    def run_codex_config(self, bin_dir, tmp, tester=False):
        env = {
            "PATH": os.environ.get("PATH", ""),
            "BLOCKAGENT_HOME": tmp,
            "PROMPT_FILE": str(ROOT / "prompts/how-to-play.md"),
        }
        if tester:
            env["TESTER_PROMPT_FILE"] = str(ROOT / "prompts/tester.md")
        res = subprocess.run([str(bin_dir / "codex-config"), "48800"], capture_output=True, text=True, env=env)
        self.assertEqual(0, res.returncode, res.stderr + res.stdout)
        return tomllib.loads(res.stdout)

    def test_codex_config_lists_tool_signatures(self):
        snapshot = json.loads((ROOT / "src/test/resources/blockagent/tools-snapshot.json").read_text(encoding="utf-8"))
        with tempfile.TemporaryDirectory() as tmp:
            conf = self.run_codex_config(ROOT / "bin", tmp)
        dev = conf["developer_instructions"]
        sigs = dev[dev.index("## 工具速查"):]
        self.assertEqual(len(snapshot), sigs.count("\n- "))
        self.assertIn("- goto(x:int, y?:int, z:int, ", sigs)
        self.assertIn("action:list|put|take", sigs)
        self.assertNotIn("ALL_TOOLS.map", dev)
        self.assertNotIn("mcp__planner__request_plan", dev)
        self.assertIn("工具速查", conf["compact_prompt"])

    def test_codex_config_appends_tester_prompt_after_how_to_play(self):
        how_to_play = (ROOT / "prompts/how-to-play.md").read_text(encoding="utf-8")
        tester = (ROOT / "prompts/tester.md").read_text(encoding="utf-8")
        with tempfile.TemporaryDirectory() as tmp:
            plain = self.run_codex_config(ROOT / "bin", tmp)["developer_instructions"]
            with_tester = self.run_codex_config(ROOT / "bin", tmp, tester=True)["developer_instructions"]
        self.assertTrue(plain.startswith(how_to_play), plain[:200])
        self.assertNotIn(tester.strip(), plain)
        self.assertTrue(with_tester.startswith(how_to_play), with_tester[:200])
        self.assertIn(tester.strip(), with_tester)
        self.assertLess(with_tester.index(tester.strip()), with_tester.index("## Codex 工具呼叫注意"))

    def test_codex_config_without_snapshot_keeps_all_tools_lookup(self):
        with tempfile.TemporaryDirectory() as tmp:
            bin_copy = Path(tmp) / "bin"
            shutil.copytree(ROOT / "bin", bin_copy, ignore=shutil.ignore_patterns("__pycache__"))
            conf = self.run_codex_config(bin_copy, tmp)
        self.assertNotIn("工具速查", conf["developer_instructions"])
        self.assertIn("ALL_TOOLS.map", conf["developer_instructions"])
        self.assertNotIn("工具速查", conf["compact_prompt"])


if __name__ == "__main__":
    unittest.main()
