"""Authenticated purchase review records for the assistant."""
from datetime import UTC, datetime
from uuid import UUID

from fastapi import APIRouter, HTTPException
from pydantic import BaseModel, Field
from sqlalchemy import select

from .api import Actor, Command, Database
from .orders import OrderReview, PurchaseReview, new_review, view
from .storage import execute_once

router = APIRouter(prefix="/v1/assistant/orders", tags=["助手订单"])


class MerchantReport(BaseModel):
    merchant_ref: str | None = Field(default=None, max_length=100)


@router.get("")
def list_reviews(db: Database, actor: Actor):
    rows = db.scalars(select(PurchaseReview).where(PurchaseReview.user_id == actor.id)
                     .order_by(PurchaseReview.created_at.desc(), PurchaseReview.id).limit(40))
    return [view(row) for row in rows]


@router.post("", status_code=201)
def confirm_review(body: OrderReview, db: Database, actor: Actor, command: Command):
    return execute_once(db, actor.id, command.key, command.path, command.payload,
                        lambda: new_review(db, actor, body))


@router.post("/{order_id}/report")
def report_merchant_order(order_id: UUID, body: MerchantReport, db: Database, actor: Actor, command: Command):
    def report():
        item = db.scalar(select(PurchaseReview).where(PurchaseReview.id == str(order_id),
                         PurchaseReview.user_id == actor.id).with_for_update())
        if item is None:
            raise HTTPException(404, "找不到该订单记录")
        if item.status != "merchant_reported":
            item.status = "merchant_reported"
            item.merchant_ref = body.merchant_ref.strip() if body.merchant_ref else None
            item.reported_at = datetime.now(UTC)
        return view(item)

    return execute_once(db, actor.id, command.key, command.path, command.payload, report)
