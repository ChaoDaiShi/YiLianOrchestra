"""Assistant order review and merchant handoff. This module never submits payment."""
from datetime import UTC, datetime
from decimal import Decimal
import re
from urllib.parse import urlsplit
from uuid import uuid4

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator
from sqlalchemy import DateTime, ForeignKey, Integer, String, Text
from sqlalchemy.orm import Mapped, mapped_column

from .storage import Base

MONEY = r"(\d{1,7}(?:\.\d{1,2})?)\s*元"
ORDER_START = re.compile(r"^(?:请|帮我|我想|我要|给我|准备|确认|\s)*(?:下单|下个单|买下|购买|订单确认)\s*")
QUANTITY = re.compile(r"(\d{1,3})\s*(?:件|份|盒|个|瓶|本|双|袋|包|套)")
HTTPS = re.compile(r"https://[^\s，。；、！）》]+", re.I)
FIELDS = ("title", "merchant", "quantity", "unit_minor", "shipping_minor", "checkout_url")
QUESTIONS = {
    "title": "商品是什么？",
    "merchant": "你打算在哪家店购买？例如「商家茶叶店」。",
    "quantity": "需要几件？例如「2盒」。",
    "unit_minor": "每件是多少钱？例如「单价38元」。",
    "shipping_minor": "运费是多少？例如「运费6元」或「包邮」。",
}


def cents(value):
    return int(Decimal(value) * 100)


def checkout(value):
    if value is None or not value.strip():
        return None
    value = value.strip()
    parsed = urlsplit(value)
    if (parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password
            or re.search(r"\s|\\", value)):
        raise ValueError("商家结账地址需为 HTTPS 链接")
    return value


def reviewed_fields(previous, text, first):
    fields = {name: value for name, value in previous.items() if name in FIELDS}
    amount = re.search(r"(?:单价|每[件份盒个瓶本双袋包套])\s*(?:为|是|：|:)?\s*" + MONEY, text)
    freight = re.search(r"(?:运费|邮费|配送费)\s*(?:为|是|：|:)?\s*" + MONEY, text)
    quantity = QUANTITY.search(text)
    store = re.search(r"(?:商家|店铺)\s*(?:是|为|：|:)?\s*([^，。；、\n]+)", text)
    url = HTTPS.search(text)
    if url:
        fields["checkout_url"] = checkout(url[0])
    if quantity:
        fields["quantity"] = int(quantity[1])
    if amount:
        fields["unit_minor"] = cents(amount[1])
    if freight:
        fields["shipping_minor"] = cents(freight[1])
    elif "包邮" in text or "免运费" in text:
        fields["shipping_minor"] = 0
    if store:
        fields["merchant"] = re.split(r"链接|https?://|单价|运费", store[1], 1)[0].strip()
    if first:
        title = ORDER_START.sub("", text)
        title = re.split(r"[，。；\n]|单价|每[件份盒个瓶本双袋包套]|运费|邮费|商家|店铺|链接|https?://", title, 1)[0]
        title = QUANTITY.sub("", title).strip()
        if title:
            fields["title"] = title[:120]
    pending = previous.get("asked")
    if pending in {"title", "merchant"} and not fields.get(pending):
        if not (quantity or amount or freight or store or url):
            fields[pending] = text.strip()[:120]
    if pending == "unit_minor" and not amount and not freight:
        bare_price = re.fullmatch(MONEY, text.strip())
        if bare_price:
            fields["unit_minor"] = cents(bare_price[1])
    if pending == "shipping_minor" and not freight and fields.get("shipping_minor") is None:
        bare_price = re.fullmatch(MONEY, text.strip())
        if bare_price:
            fields["shipping_minor"] = cents(bare_price[1])
    return fields


class OrderReview(BaseModel):
    model_config = ConfigDict(extra="forbid")

    title: str = Field(min_length=1, max_length=120)
    merchant: str = Field(min_length=1, max_length=120)
    quantity: int = Field(strict=True, ge=1, le=999)
    unit_minor: int = Field(strict=True, ge=0, le=100_000_000)
    shipping_minor: int = Field(strict=True, ge=0, le=10_000_000)
    total_minor: int = Field(strict=True, ge=0, le=100_000_000_000)
    checkout_url: str | None = Field(default=None, max_length=1800)

    @field_validator("title", "merchant")
    @classmethod
    def validate_name(cls, value):
        if not value.strip():
            raise ValueError("名称不能为空")
        return value.strip()

    @field_validator("checkout_url")
    @classmethod
    def validate_checkout(cls, value):
        return checkout(value)

    @model_validator(mode="after")
    def verify_total(self):
        if self.quantity * self.unit_minor + self.shipping_minor != self.total_minor:
            raise ValueError("订单总额与单价、数量和运费不一致")
        return self


class PurchaseReview(Base):
    __tablename__ = "assistant_purchase_reviews"

    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    user_id: Mapped[str] = mapped_column(ForeignKey("users.id"), index=True)
    title: Mapped[str] = mapped_column(Text)
    merchant: Mapped[str] = mapped_column(Text)
    quantity: Mapped[int] = mapped_column(Integer)
    unit_minor: Mapped[int] = mapped_column(Integer)
    shipping_minor: Mapped[int] = mapped_column(Integer)
    total_minor: Mapped[int] = mapped_column(Integer)
    checkout_url: Mapped[str | None] = mapped_column(Text)
    status: Mapped[str] = mapped_column(String(24))
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True))
    merchant_ref: Mapped[str | None] = mapped_column(Text)
    reported_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))


def new_review(session, actor, reviewed):
    item = PurchaseReview(id=str(uuid4()), user_id=actor.id, **reviewed.model_dump(),
                          status="awaiting_merchant", created_at=datetime.now(UTC))
    session.add(item)
    return view(item)


def view(item):
    return {key: getattr(item, key) for key in ("id", "status", "title", "merchant", "quantity",
        "unit_minor", "shipping_minor", "total_minor", "checkout_url", "merchant_ref")} | {
        "created_at": item.created_at.isoformat(),
        "reported_at": item.reported_at.isoformat() if item.reported_at else None,
    }
