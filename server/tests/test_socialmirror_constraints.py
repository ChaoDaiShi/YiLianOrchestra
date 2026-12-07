from orchestra.socialmirror import parse_suggestions


def test_rewrite_rejects_invented_money_time_and_commitments():
    draft = "我今天无法按原计划验收，费用上限200元。"
    unsafe = [
        "我今天无法按原计划验收，费用上限300元。",
        "我今天无法按原计划验收，费用上限200元，我保证明天完成。",
        "抱歉，我今天无法按原计划验收，费用上限200元。",
        "我今天可以按原计划验收，费用上限200元。",
    ]
    for item in unsafe:
        assert parse_suggestions({"clear_firm": item, "collaborative": "今天无法按原计划验收，费用上限200元。"}, draft) == []


def test_rewrite_keeps_numeric_facts_and_equivalent_relative_dates():
    draft = "我今天不能交付，预算200元。"
    output = {
        "clear_firm": "今日不能交付，预算为¥200。",
        "collaborative": "我今天无法交付，预算是200元。我们可以先确认安排。",
    }
    assert len(parse_suggestions(output, draft)) == 2
