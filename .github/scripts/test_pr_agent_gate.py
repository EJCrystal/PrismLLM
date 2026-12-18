"""pr_agent_gate.py 的审查覆盖与代码锚点单元测试。

背景：PR #220 的三条 finding 正文 token（cost_amount 等下划线标识符）
不含点号连接的 a.b 形式，旧版 code_tokens 全部过滤为空，stale 检测
永远返回 False，导致已修复/误报的意见永久 ACTIVE 卡住 AI Review Gate。

运行：python3 .github/scripts/test_pr_agent_gate.py
"""

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))

from pr_agent_gate import code_like, code_tokens, recent_review_coverage

REVIEW_SINCE = "2026-12-18T10:07:00Z"
OLD_REVIEW_TIME = "2026-12-18T08:41:56Z"
REVIEW_HEAD = "38a784a4883bbddcef33d0ef731c58da28a3cc34"


def test_snake_case_identifier_is_code():
    assert code_tokens("趋势 SQL 对 `cost_amount` 使用 `sum`") == ["cost_amount"]


def test_camel_case_identifier_is_code():
    assert code_tokens("返回为 `costUsd` 与 `costCurrency`") == ["costUsd", "costCurrency"]


def test_compound_expression_is_code():
    assert code_tokens("使用 `costUsd = costs[id]` 取值") == ["costUsd = costs[id]"]


def test_bracket_expression_is_code():
    assert code_tokens("通过 `toMap()` 与 `costs[id]`") == ["toMap()", "costs[id]"]


def test_plain_words_are_not_code():
    assert code_tokens("普通词 `reason` 和 `state` 不是锚点") == []


def test_long_lowercase_words_are_not_code():
    # CodeRabbit review：`validation` 这类长小写词在正文里常见，
    # 若当锚点，标注行附近没该词就会把仍有效的意见误判 stale。
    assert code_tokens("补充 `validation` 的回归测试") == []
    assert code_tokens("检查 `implementation` 是否覆盖 `cost_amount`") == ["cost_amount"]


def test_chinese_is_not_code():
    assert code_tokens("`未分配费用` 被覆盖") == []


def test_short_tokens_filtered():
    assert code_tokens("`sum` 和 `null` 太短") == []


def test_urls_and_paths_filtered():
    assert code_tokens("见 `http://x.y/z` 与 `/abs/path`") == []


def test_dedup_preserves_order():
    assert code_tokens("`cost_amount` 后又提 `cost_amount`") == ["cost_amount"]


def test_code_like_direct():
    assert code_like("cost_amount")
    assert code_like("costUsd")
    assert code_like("a.b")
    assert code_like("x = y[1]")
    assert not code_like("reason")
    assert not code_like("状态")


def review_comment(body, created_at, updated_at=None, author="github-actions[bot]"):
    return {"body": body, "created_at": created_at, "updated_at": updated_at, "user": {"login": author}}


def test_persistent_review_uses_edited_body_for_coverage():
    report = review_comment(
        "## PR Reviewer Guide\n\n⚠️ **Review coverage:** Some files were not included.",
        OLD_REVIEW_TIME,
        REVIEW_SINCE,
    )
    notice = review_comment("**[Persistent review](https://github.com/example)** updated", REVIEW_SINCE)
    assert recent_review_coverage([report, notice], REVIEW_SINCE, REVIEW_HEAD) == "incomplete"
    assert recent_review_coverage([notice], REVIEW_SINCE, REVIEW_HEAD) == "missing"


def test_review_coverage_accepts_only_recent_reports_from_known_bots():
    body = "## PR Reviewer Guide\n\n<!-- pr-agent:review:full -->"
    stale = review_comment(body, OLD_REVIEW_TIME)
    unauthorized = review_comment(body, REVIEW_SINCE, author="unrelated-bot[bot]")
    fresh = review_comment(body, REVIEW_SINCE)
    assert recent_review_coverage([stale, unauthorized], REVIEW_SINCE, REVIEW_HEAD) == "missing"
    assert recent_review_coverage([stale, fresh], REVIEW_SINCE, REVIEW_HEAD) == "complete"


def test_persistent_review_must_match_the_current_head():
    def report(head):
        body = f"## PR Reviewer Guide\n\n#### (Review updated until commit https://github.com/example/project/commit/{head})"
        return review_comment(body, OLD_REVIEW_TIME, REVIEW_SINCE)

    assert recent_review_coverage([report("0" * 40)], REVIEW_SINCE, REVIEW_HEAD) == "missing"
    assert recent_review_coverage([report(REVIEW_HEAD)], REVIEW_SINCE, REVIEW_HEAD) == "complete"


def test_review_coverage_detects_failed_chunks():
    report = review_comment("## PR Reviewer Guide\n\n1 chunk(s) failed", REVIEW_SINCE)
    assert recent_review_coverage([report], REVIEW_SINCE, REVIEW_HEAD) == "failed_chunks"


def run_all() -> int:
    tests = [fn for name, fn in sorted(globals().items()) if name.startswith("test_")]
    failed = 0
    for fn in tests:
        try:
            fn()
            print(f"PASS {fn.__name__}")
        except AssertionError as exc:
            failed += 1
            print(f"FAIL {fn.__name__}: {exc}")
    print(f"{len(tests) - failed}/{len(tests)} passed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(run_all())
