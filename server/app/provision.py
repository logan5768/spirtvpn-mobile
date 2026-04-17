"""Provision endpoint — POST /api/v1/provision.

Validates 8-digit code → picks least-loaded node →
creates user in Marzneshin → returns Hysteria2 + Yggdrasil configs.
"""

import logging

import bcrypt
from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse
from slowapi import Limiter
from slowapi.util import get_remote_address
from sqlalchemy.orm import Session

from app.config import settings
from app.database import get_db
from app.marzneshin import create_user, get_hysteria2_auth
from app.models import Activation, Code, Node
from app.schemas import (
    Hysteria2Config,
    ProvisionRequest,
    ProvisionResponse,
    YggdrasilConfig,
)

logger = logging.getLogger(__name__)

router = APIRouter(prefix="/api/v1", tags=["provision"])


def _get_real_ip(request: Request) -> str:
    forwarded = request.headers.get("X-Forwarded-For")
    if forwarded:
        return forwarded.split(",")[0].strip()
    return get_remote_address(request)


limiter = Limiter(key_func=_get_real_ip)


def _verify_code(plain_code: str, hashed: str) -> bool:
    return bcrypt.checkpw(plain_code.encode("utf-8"), hashed.encode("utf-8"))


def _pick_node(db: Session) -> Node | None:
    """Pick enabled node with least users (least-users balancing)."""
    return (
        db.query(Node)
        .filter(Node.enabled == True)
        .order_by(Node.user_count.asc())
        .first()
    )


@router.post("/provision")
@limiter.limit("5/10minutes")
def provision(body: ProvisionRequest, request: Request, db: Session = Depends(get_db)):
    """Validate code → create Marzneshin user → return configs."""

    client_ip = _get_real_ip(request)
    logger.info("Provision attempt from IP=%s", client_ip)

    # 1. Validate code
    all_codes: list[Code] = db.query(Code).all()
    matched_code: Code | None = None
    for code_row in all_codes:
        if _verify_code(body.code, code_row.code_hash):
            matched_code = code_row
            break

    if matched_code is None:
        logger.warning("Invalid code from IP=%s", client_ip)
        return JSONResponse(status_code=404, content={"error": "invalid_code"})

    # 2. Pick node (least-users)
    node = _pick_node(db)
    if node is None:
        logger.error("No enabled nodes available")
        return JSONResponse(status_code=503, content={"error": "no_nodes_available"})

    # 3. Create user in Marzneshin
    marz_user = create_user(node, days=30, label=f"code:{matched_code.label}")
    if marz_user is None:
        logger.error("Marzneshin user creation failed on node %s", node.name)
        return JSONResponse(status_code=502, content={"error": "marzneshin_error"})

    username = marz_user.get("username", "")
    sub_url = marz_user.get("subscription_url", "")

    # 4. Get hysteria2 auth from subscription
    auth = get_hysteria2_auth(node, sub_url)
    if auth is None:
        logger.error("Failed to extract hysteria2 auth for user %s", username)
        return JSONResponse(status_code=502, content={"error": "subscription_parse_error"})

    # 5. Log activation
    activation = Activation(
        code_id=matched_code.id,
        node_id=node.id,
        ip_address=client_ip,
        marzneshin_username=username,
    )
    matched_code.activation_count += 1
    node.user_count += 1
    db.add(activation)
    db.commit()

    logger.info(
        "Provisioned user=%s on node=%s (code=%s, IP=%s)",
        username, node.name, matched_code.label, client_ip,
    )

    # 6. Build response
    peers = [p.strip() for p in settings.yggdrasil_peers.split(",") if p.strip()]

    return ProvisionResponse(
        hysteria2=Hysteria2Config(
            server=f"{node.hysteria2_host}:{node.hysteria2_port}",
            auth=auth,
            tls={"sni": node.hysteria2_sni},
        ),
        yggdrasil=YggdrasilConfig(
            peers=peers,
            proxyHost=node.ygg_proxy_host,
            proxyPort=node.ygg_proxy_port,
        ),
    )
