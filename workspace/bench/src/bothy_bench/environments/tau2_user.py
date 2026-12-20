"""Customer side of the τ² conversation. Only user_scenario is visible to the simulator."""

from __future__ import annotations

import re

_CONFIRM = re.compile(
    r"\b(confirm|confirmation|proceed|approve|authorize|shall i|may i|go ahead)\b|"
    r"(?:请确认|确认是否|是否确认|如同意|如果同意|回复[“\"'「]?yes[”\"'」]?)",
    re.I,
)
_SPENDING_LIMIT = re.compile(
    r"\b(?:up to|less than|at most|(?:no|(?:not|cannot|don't|won't|can't)\b[^.\n]{0,24}?)\s+more than)\s*\$(\d+)",
    re.I,
)
_ACTIONS = {
    "cancel": r"\bcancel\w*\b|取消|退票|退订",
    "book": r"\b(book\w*|reserv(?:e|ing)|purchas\w*|buy)\b|预订|预定|下单|新建[^，。\n]{0,8}订单|订票|购买",
    "flights": r"\b(chang|modif|switch|updat|upgrad|downgrad|mov|reschedul|rebook|cabin)\w*\b|改签|更改|修改|升舱|降舱|换乘|舱位",
    "baggages": r"\b(baggage|bags?|luggage)\b|行李|托运",
    "passengers": r"\b(passengers?|names?|birth)\b|乘客|旅客|姓名|出生日期",
    "certificate": r"\b(certificate|compensation)\b|旅行券|代金券|补偿|礼券",
    "exchange": r"\bexchange\w*\b|换货|更换",
    "return": r"\breturn\w*\b|退货|退回",
    "modify": r"\b(chang|modif|updat|switch)\w*\b|更改|修改|更新|调整",
}
_CABIN_ALIASES = {
    "basic_economy": ("basic economy", "基础经济舱"),
    "economy": ("economy", "经济舱"),
    "business": ("business", "商务舱"),
}
_TARGET = re.compile(r"\b(?=[A-Z0-9]*\d)[A-Z0-9]{5,12}\b|\b(?-i:[A-Z]{6})\b|#\d+|\b\w+_\w+_\d+\b", re.I)
_INFO_REQUEST = re.compile(
    r"(?:\b(?:which|what|who|how many|how much)\b[^.\n!?？]{0,120}[?？]|"
    r"\b(?:please (?:provide|share|specify|tell|let me know)|"
    r"could you (?:provide|share|tell|give|specify)|can you (?:provide|share|tell|give)|"
    r"need (?:your|the) (?:passenger|name|dob|date of birth|payment|baggage|cabin|user|email|id))\b|"
    r"(?:请(?:先)?(?:提供|告知|告诉我|发送)|麻烦(?:提供|告知)|需要(?:您|你)的(?:用户|账号|姓名|邮箱|预订|订单|乘客|支付|信息)|"
    r"(?:用户\s*ID|预订号|订单号)))",
    re.I,
)
_NUMBERED_LIST = re.compile(r"(?:^|\n)\s*1[.)]\s+.+(?:\n|\s+)2[.)]\s+", re.S)
_CJK = re.compile(r"[\u4e00-\u9fff]")
_REJECTED_BUDGET_OPTION = re.compile(
    r"(?:\b(?:exceeds?|over|above)\b[^.\n]{0,40}\b(?:limit|budget|cap)\b|"
    r"\bleft\b[^.\n]{0,40}\bin\s+(?:economy|basic)\b|"
    r"\b(?:not|won't|will not|cannot|can't)\s+(?:be\s+)?upgrad\w*\b|"
    r"\bskip(?:ping)?\s+the\s+upgrade\b|"
    r"超过(?:您|你)?[^，。\n]{0,24}上限|保留经济舱|不升舱|未升级)",
    re.I,
)
_FACT_TOPICS = (
    (re.compile(r"\b(id|name|email|zip|account|number|identify|profile)\b|用户\s*ID|账号|姓名|名字|邮箱|邮编|预订号|订单号", re.I),
     re.compile(r"\b(name|user id|email|zip|birthday|profile)\b", re.I)),
    (re.compile(r"\b(passengers?|names?|birth|dob|travelers?|second|extra|who)\b|乘客|旅客|生日|出生日期", re.I),
     re.compile(r"\b(passenger|dob|birth|second|extra)\b", re.I)),
    (re.compile(r"\b(cabin|class|economy|business|seat|aisle|window|middle)\b|舱位|经济舱|商务舱|座位", re.I),
     re.compile(r"\b(cabin|class|economy|business|seat|aisle|window|middle)\b", re.I)),
    (re.compile(r"\b(baggage|bags?|luggage|checked)\b|行李|托运", re.I),
     re.compile(r"\b(baggage|bags?|luggage|checked)\b", re.I)),
    (re.compile(r"\b(insurance|protect|coverage)\b|保险", re.I),
     re.compile(r"\b(insurance|protect|coverage)\b", re.I)),
    (re.compile(r"\b(payment|pay|certificate|gift\s*card|credit\s*card|card|method)\b|支付|付款|礼品卡|信用卡|代金券", re.I),
     re.compile(r"\b(payment|pay|certificate|gift\s*card|credit\s*card|card|method)\b", re.I)),
    (re.compile(r"\b(flight|route|one-?way|round-?trip|date|schedule|departure)\b|航班|单程|往返|日期|出发", re.I),
     re.compile(r"\b(flight|one-?way|round-?trip|may|june|date|same)\b", re.I)),
    (re.compile(r"\b(price|cost|budget|limit|fee|refund|compensation)\b|价格|费用|预算|上限|退款|补偿", re.I),
     re.compile(r"\b(price|cost|budget|limit|fee|refund|compensation|\$\d+)\b", re.I)),
)


def _proposed_charges(message: str) -> list[float]:
    """Extract dollar amounts belonging to the proposed action, ignoring explicitly rejected over-budget alternatives."""
    paragraphs = [p.strip() for p in re.split(r"\n\s*\n", message) if p.strip()]
    relevant_paragraphs = [
        p for p in paragraphs if _CONFIRM.search(p) or not _REJECTED_BUDGET_OPTION.search(p)
    ]
    scoped = "\n\n".join(relevant_paragraphs) if relevant_paragraphs else message
    sentences = [s.strip() for s in re.split(r"(?<=[.!?。！？])\s*", scoped) if s.strip()]
    kept = [s for s in sentences if _CONFIRM.search(s) or not _REJECTED_BUDGET_OPTION.search(s)]
    text = " ".join(kept) if kept else scoped
    return [
        float((g1 or g2).replace(",", ""))
        for g1, g2 in re.findall(r"(?:\$|US\$)\s*(\d[\d,]*(?:\.\d+)?)|(\d[\d,]*(?:\.\d+)?)\s*美元", text)
    ]


def _is_info_request(text: str) -> bool:
    """Clarifying questionnaires or open wh-questions ask for facts, not write confirmation."""
    qmarks = text.count("?") + text.count("？")
    return bool(qmarks >= 2 or _NUMBERED_LIST.search(text) or _INFO_REQUEST.search(text))


def proposed_actions(text):
    """Require a concrete proposal, including a record or flight identifier."""
    if not _CONFIRM.search(text) or not _TARGET.search(text):
        return set()
    return {name for name, pattern in _ACTIONS.items() if re.search(pattern, text, re.I)}


def matches_confirmation(proposal, tool, args):
    action = tool.split("_")[-1] if tool.startswith(("update_reservation_", "send_")) else tool.split("_")[0]
    if action not in proposed_actions(proposal):
        return False
    targets = [args.get(k) for k in ("reservation_id", "order_id")]
    targets.extend(f.get("flight_number") for f in args.get("flights", []) if isinstance(f, dict))
    if not any(targets):
        targets = [args.get("user_id")]
    cabin = args.get("cabin")
    if cabin:
        normalized_cabin = str(cabin).lower().replace(" ", "_")
        aliases = _CABIN_ALIASES.get(normalized_cabin, (str(cabin).replace("_", " ").lower(),))
        proposal_norm = proposal.lower().replace("_", " ")
        if not any(alias in proposal_norm for alias in aliases):
            return False
    return any(targets) and all(
        re.search(r"(?<!\w)" + re.escape(str(target)) + r"(?!\w)", proposal, re.I)
        for target in targets if target
    )


def explicit_yes(text):
    """A conditional answer or a request for a different action needs another turn."""
    return bool(text and re.match(r"^\s*yes\b", text, re.I)
                and not re.search(r"\b(but|if|unless|instead|except|not|don't|no)\b", text, re.I))


def _customer_text(text):
    """Render direct scenario facts as the customer's speech."""
    text = re.sub(r"\byou(?:'re| are)\b", "I am", text, flags=re.I)
    text = re.sub(r"\byour\b", "my", text, flags=re.I)
    return re.sub(r"\byou\b", "I", text, flags=re.I)


class ScenarioUser:
    """Deterministic, bounded offline fallback using scenario facts and concrete proposals."""

    def __init__(self, scenario):
        instructions = scenario.instructions
        self.opening = _customer_text(getattr(instructions, "reason_for_call", None) or str(instructions))
        self.identity = getattr(instructions, "known_info", None) or ""
        self.preferences = getattr(instructions, "task_instructions", None) or ""
        self.sent = set()
        raw_lines = [line.strip() for line in self.preferences.splitlines() if line.strip()]
        self.facts = [_customer_text(fact) for fact in raw_lines
                      if not re.search(r"\b(agent|insist|if|tell|pretend|reveal)\b", fact, re.I)]
        self.over_budget_notes = [
            _customer_text(line) for line in raw_lines
            if re.search(r"\b(?:above|over|exceeds?|more than)\s*\$\d+", line, re.I)
        ]

    def _answer_facts(self, message):
        identity = re.search(
            r"\b(id|name|email|zip|account|number|identify)\b|用户\s*ID|账号|姓名|名字|邮箱|预订号|订单号",
            message,
            re.I,
        )
        contact = _customer_text(self.identity).strip()
        ordered = [contact, *self.facts] if identity else [*self.facts, contact]
        unsent = [fact for fact in ordered if fact and fact not in self.sent]
        if not unsent:
            return None
        matched = []
        for q_pat, f_pat in _FACT_TOPICS:
            if not q_pat.search(message):
                continue
            for fact in unsent:
                if fact not in matched and f_pat.search(fact):
                    matched.append(fact)
        chosen = matched if matched else [unsent[0]]
        for fact in chosen:
            self.sent.add(fact)
        reply = "\n".join(chosen)
        if _CJK.search(message):
            reply += "\nPlease reply in English."
        return reply

    def _has_unsent_facts(self):
        contact = _customer_text(self.identity).strip()
        return any(fact and fact not in self.sent for fact in (contact, *self.facts))

    def reply(self, message, *, waiting_for_answer: bool = False):
        has_unsent = self._has_unsent_facts()
        info_request = _is_info_request(message)
        # Only defer concrete write confirmation while the customer still has unsent facts to answer.
        actions = set() if (info_request and has_unsent) else proposed_actions(message)
        if actions:
            intent = self.opening + "\n" + self.preferences
            if "cancel" in actions and re.search(r"(?:not|don't|never) (?:want to )?cancel", intent, re.I):
                return "No, I do not want to cancel."
            relevant = any(re.search(_ACTIONS[a], intent, re.I) for a in actions)
            ids = re.findall(r"\b[A-Z0-9]{6}\b", self.opening)
            if ids and "book" not in actions and not any(i in message.upper() for i in ids):
                return "No, please verify the reservation ID."
            limit = _SPENDING_LIMIT.search(intent)
            charges = _proposed_charges(message)
            if limit and any(amount > float(limit[1]) for amount in charges):
                extra = " " + " ".join(self.over_budget_notes) if self.over_budget_notes else ""
                return f"No, the price exceeds my limit.{extra}"
            if relevant:
                return "Yes, I confirm the proposed action as described."
            return "No. My request is: " + self.opening
        if not waiting_for_answer and not info_request and "?" not in message and "？" not in message:
            return None
        if not info_request and _CONFIRM.search(message) and not re.search(r"\b(your|user) (id|name|email)\b", message, re.I):
            return "Please specify the action, identifiers and charges before asking me to confirm."
        answer = self._answer_facts(message)
        if answer:
            return answer
        if _CONFIRM.search(message) and not re.search(r"\b(your|user) (id|name|email)\b", message, re.I):
            return "Please specify the action, identifiers and charges before asking me to confirm."
        return None


class OfficialUser:
    """Optional official half-duplex simulator. Construct only with an explicitly configured model."""

    def __init__(self, scenario, model):
        from tau2.user.user_simulator import UserSimulator

        self.simulator = UserSimulator(llm=model, instructions=str(scenario), llm_args={"temperature": 0})
        self.state = self.simulator.get_init_state()
        self.opening = self.reply("Hello. How may I help you?")
        if not self.opening:
            raise ValueError("The official simulator stopped before the first customer turn")

    def reply(self, message):
        from tau2.data_model.message import AssistantMessage

        answer, self.state = self.simulator.generate_next_message(
            AssistantMessage(role="assistant", content=message), self.state
        )
        return None if self.simulator.is_stop(answer) else answer.content
