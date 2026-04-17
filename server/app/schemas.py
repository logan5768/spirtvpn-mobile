"""Pydantic request/response schemas."""

from pydantic import BaseModel, Field


# ── Provision ────────────────────────────────────────────

class ProvisionRequest(BaseModel):
    code: str = Field(..., min_length=8, max_length=8, pattern=r"^\d{8}$")


class Hysteria2Config(BaseModel):
    server: str       # host:port
    auth: str         # unique per-user password from Marzneshin
    tls: dict         # {"sni": "..."}


class YggdrasilConfig(BaseModel):
    peers: list[str]
    proxyHost: str
    proxyPort: int


class ProvisionResponse(BaseModel):
    hysteria2: Hysteria2Config
    yggdrasil: YggdrasilConfig


class ErrorResponse(BaseModel):
    error: str


# ── Admin: Node management ──────────────────────────────

class NodeCreate(BaseModel):
    name: str
    hysteria2_host: str
    hysteria2_port: int = 443
    hysteria2_sni: str
    marzneshin_url: str
    marzneshin_user: str
    marzneshin_pass: str
    marzneshin_service_id: int = 1
    ygg_proxy_host: str
    ygg_proxy_port: int = 1080


class NodeInfo(BaseModel):
    id: str
    name: str
    enabled: bool
    hysteria2_host: str
    hysteria2_port: int
    hysteria2_sni: str
    ygg_proxy_host: str
    ygg_proxy_port: int
    user_count: int

    model_config = {"from_attributes": True}
