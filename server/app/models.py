"""SQLAlchemy models — nodes, codes, and activations."""

import uuid
from datetime import datetime, timezone

from sqlalchemy import Boolean, Column, DateTime, ForeignKey, Integer, String, Text
from sqlalchemy.orm import relationship

from app.database import Base


def _utcnow() -> datetime:
    return datetime.now(timezone.utc)


class Node(Base):
    """VPS node with Hysteria2 + Yggdrasil + Marzneshin."""
    __tablename__ = "nodes"

    id = Column(String(36), primary_key=True, default=lambda: str(uuid.uuid4()))
    name = Column(Text, nullable=False)               # e.g. "EU-1"
    enabled = Column(Boolean, default=True)

    # Hysteria2
    hysteria2_host = Column(Text, nullable=False)      # spirtvpn.ru
    hysteria2_port = Column(Integer, default=443)
    hysteria2_sni = Column(Text, nullable=False)       # spirtvpn.ru

    # Marzneshin API on this node
    marzneshin_url = Column(Text, nullable=False)      # https://localhost:8000
    marzneshin_user = Column(Text, nullable=False)     # admin
    marzneshin_pass = Column(Text, nullable=False)     # admin
    marzneshin_service_id = Column(Integer, default=1) # hysteria2 service ID

    # Yggdrasil SOCKS5 proxy on this node
    ygg_proxy_host = Column(Text, nullable=False)      # 200:d396:...
    ygg_proxy_port = Column(Integer, default=1080)

    # Stats
    user_count = Column(Integer, default=0)
    created_at = Column(DateTime(timezone=True), default=_utcnow)

    activations = relationship("Activation", back_populates="node")


class Code(Base):
    __tablename__ = "codes"

    id = Column(String(36), primary_key=True, default=lambda: str(uuid.uuid4()))
    code_hash = Column(Text, nullable=False)
    label = Column(Text, nullable=True)
    created_at = Column(DateTime(timezone=True), default=_utcnow)
    activation_count = Column(Integer, default=0)

    activations = relationship("Activation", back_populates="code", cascade="all, delete-orphan")


class Activation(Base):
    __tablename__ = "activations"

    id = Column(String(36), primary_key=True, default=lambda: str(uuid.uuid4()))
    code_id = Column(String(36), ForeignKey("codes.id"), nullable=False)
    node_id = Column(String(36), ForeignKey("nodes.id"), nullable=True)
    activated_at = Column(DateTime(timezone=True), default=_utcnow)
    ip_address = Column(Text, nullable=True)
    marzneshin_username = Column(Text, nullable=True)  # username created in Marzneshin

    code = relationship("Code", back_populates="activations")
    node = relationship("Node", back_populates="activations")
