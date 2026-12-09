"""Verified mainland China public holiday notices used by read-only answers."""

import re


NOTICES = {
    2026: (
        "https://www.beijing.gov.cn/zhengce/zhengcefagui/202511/t20251104_4258873.html",
        (
            ("元旦", "1月1日至1月3日", 3, "1月4日"),
            ("春节", "2月15日至2月23日", 9, "2月14日、2月28日"),
            ("清明节", "4月4日至4月6日", 3, ""),
            ("劳动节", "5月1日至5月5日", 5, "5月9日"),
            ("端午节", "6月19日至6月21日", 3, ""),
            ("中秋节", "9月25日至9月27日", 3, ""),
            ("国庆节", "10月1日至10月7日", 7, "9月20日、10月10日"),
        ),
    ),
    2027: (
        "https://www.forestry.gov.cn/lyj/1/szxx/20261105/695102.html",
        (
            ("元旦", "1月1日至1月3日", 3, ""),
            ("春节", "2月5日至2月13日", 9, "1月31日、2月14日"),
            ("清明节", "4月3日至4月5日", 3, ""),
            ("劳动节", "5月1日至5月5日", 5, "5月8日"),
            ("端午节", "6月9日", 1, ""),
            ("中秋节", "9月15日", 1, ""),
            ("国庆节", "10月1日至10月7日", 7, "9月26日、10月9日"),
        ),
    ),
}

ALIASES = {
    "元旦": "元旦", "春节": "春节", "清明": "清明节", "劳动节": "劳动节",
    "五一": "劳动节", "端午": "端午节", "中秋": "中秋节", "国庆": "国庆节", "十一假期": "国庆节",
}
YEAR = re.compile(r"(?:19|20)\d{2}(?!\d)|去年|今年|明年|后年")
FIND = re.compile(r"查|读取|看|告诉|哪些|有什么|几天|几号|何时|什么时候|哪天|哪日|从几|怎么放|怎样放|怎么安排|怎么调休|放假吗")
EDIT = re.compile(r"^(?:(?:请|帮我|给我|我要|我想)\s*)*(?:添加|创建|新建|记下|记录|设置|添加到|提醒我|取消|修改|预约)")
PERSONAL = re.compile(r"我的(?:手机|系统)?(?:日历|日程|假期|年假|排班)|(?:手机|本机|系统)日历|个人(?:日历|日程|假期|年假)|我的(?:放假|休假)")
OTHER_REGION = re.compile(r"香港|澳门|台湾|日本|韩国|新加坡|美国|英国|澳大利亚|加拿大|德国|法国|印度|国外|境外")


def calendar_lookup(text, now):
    """Return a verified answer, an honest scope notice, or None for other intents."""
    raw = text.strip()
    if EDIT.match(raw):
        return None
    year_match = YEAR.search(raw)
    selected = {name for alias, name in ALIASES.items() if alias in raw}
    holiday = selected or re.search(r"节假日|法定假日|放假|假期|调休|补班|年假", raw)
    calendar_read = re.search(r"读取日历|查询日历|看日历|查日历", raw)
    lookup = FIND.search(raw) or year_match or raw.strip("？?。 ") in ALIASES
    if not lookup or not (holiday or calendar_read or (PERSONAL.search(raw) and "日历" in raw)):
        return None
    if PERSONAL.search(raw):
        return (
            "个人日历在手机上。请在 Android 日程查阅已授权的记录，也可以从助手查询某一天的个人安排。",
            [],
        )
    if not holiday:
        return "你想查询哪个年份的法定假期，还是某一天的日程？", []
    if OTHER_REGION.search(raw):
        return "目前可核对的是中国大陆官方放假安排。这个地区的日期请以当地政府公告为准。", []
    token = year_match[0] if year_match else "今年"
    year = int(token) if token.isdigit() else now.year + {"去年": -1, "今年": 0, "明年": 1, "后年": 2}[token]
    notice = NOTICES.get(year)
    if notice is None:
        return (
            f"当前未收录{year}年已核实的中国大陆放假调休安排。可查阅国务院政策文件库的公告。",
            [{"label": "国务院政策文件库", "url": "https://www.gov.cn/zhengce/zhengcewenjianku/"}],
        )
    source, holidays = notice
    lines = [f"{year}年中国大陆放假安排，按国务院办公厅公布的通知。"]
    for name, days, total, makeup in holidays:
        if selected and name not in selected:
            continue
        line = f"• {name} {days}（{total}天）"
        if makeup:
            line += f"，补班 {makeup}"
        lines.append(line)
    return "\n".join(lines), [{"label": f"国务院办公厅 {year}年放假通知", "url": source}]
