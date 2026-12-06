from datetime import date, datetime
from typing import Literal

from pydantic import BaseModel, Field, HttpUrl, model_validator


Topic = Literal['cinema', 'traffic', 'digital', 'public_service']
Risk = Literal['low', 'high']
VersionStatus = Literal['draft', 'in_review', 'published', 'deprecated', 'withdrawn']
Availability = Literal['available', 'needs_review']
SOURCE_CHECK_REASON = '随版本交付的官方来源核验'


class SourceRef(BaseModel):
    publisher: str
    url: HttpUrl
    accessed_at: date
    license: str
    validity: str


class KnowledgeExample(BaseModel):
    question: str
    answer: str


class KnowledgeStep(BaseModel):
    title: str
    description: str


class KnowledgeExercise(BaseModel):
    kind: Literal['single_choice'] = 'single_choice'
    question: str
    choices: list[str] = Field(min_length=2)
    answer: int = Field(ge=0)
    explanation: str

    @model_validator(mode='after')
    def answer_exists(self):
        if self.answer >= len(self.choices):
            raise ValueError('answer must index a choice')
        return self


class KnowledgeSeed(BaseModel):
    id: str = Field(pattern=r'^[a-z0-9][a-z0-9.-]+$')
    title: str
    topic: Topic
    region: str
    risk: Risk
    revision: int = Field(default=1, ge=1)
    review_due: date
    summary: str
    details: str
    applies_when: str
    keywords: list[str]
    sources: list[SourceRef] = Field(min_length=1)
    steps: list[KnowledgeStep] = Field(min_length=1)
    examples: list[KnowledgeExample] = Field(min_length=1)
    interactive_spec: KnowledgeExercise


class KnowledgeVersion(BaseModel):
    revision: int
    status: VersionStatus
    reviewer: str | None = None
    reviewed_at: datetime | None = None
    change_reason: str


class KnowledgeCard(BaseModel):
    id: str
    title: str
    topic: Topic
    region: str
    risk: Risk
    review_due: date
    sources: list[SourceRef]
    version: KnowledgeVersion
    availability: Availability
    summary: str | None = None
    details: str | None = None
    applies_when: str | None = None
    steps: list[KnowledgeStep] = Field(default_factory=list)
    examples: list[KnowledgeExample] = Field(default_factory=list)
    interactive_spec: KnowledgeExercise | None = None


class KnowledgeCatalog(BaseModel):
    items: list[KnowledgeCard]
