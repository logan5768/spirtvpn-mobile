"""Admin API — node CRUD, requires admin_token header."""

import logging

from fastapi import APIRouter, Depends, Header, HTTPException
from sqlalchemy.orm import Session

from app.config import settings
from app.database import get_db
from app.models import Node
from app.schemas import NodeCreate, NodeInfo

logger = logging.getLogger(__name__)

router = APIRouter(prefix="/api/v1/admin", tags=["admin"])


def _check_admin(x_admin_token: str = Header(...)):
    if x_admin_token != settings.admin_token:
        raise HTTPException(status_code=403, detail="invalid admin token")


@router.get("/nodes", response_model=list[NodeInfo], dependencies=[Depends(_check_admin)])
def list_nodes(db: Session = Depends(get_db)):
    return db.query(Node).order_by(Node.user_count.asc()).all()


@router.post("/nodes", response_model=NodeInfo, dependencies=[Depends(_check_admin)])
def add_node(body: NodeCreate, db: Session = Depends(get_db)):
    node = Node(
        name=body.name,
        hysteria2_host=body.hysteria2_host,
        hysteria2_port=body.hysteria2_port,
        hysteria2_sni=body.hysteria2_sni,
        marzneshin_url=body.marzneshin_url,
        marzneshin_user=body.marzneshin_user,
        marzneshin_pass=body.marzneshin_pass,
        marzneshin_service_id=body.marzneshin_service_id,
        ygg_proxy_host=body.ygg_proxy_host,
        ygg_proxy_port=body.ygg_proxy_port,
    )
    db.add(node)
    db.commit()
    db.refresh(node)
    logger.info("Node added: %s (%s)", node.name, node.id)
    return node


@router.delete("/nodes/{node_id}", dependencies=[Depends(_check_admin)])
def delete_node(node_id: str, db: Session = Depends(get_db)):
    node = db.query(Node).filter(Node.id == node_id).first()
    if not node:
        raise HTTPException(status_code=404, detail="node not found")
    db.delete(node)
    db.commit()
    logger.info("Node deleted: %s", node_id)
    return {"ok": True}


@router.put("/nodes/{node_id}/toggle", dependencies=[Depends(_check_admin)])
def toggle_node(node_id: str, db: Session = Depends(get_db)):
    node = db.query(Node).filter(Node.id == node_id).first()
    if not node:
        raise HTTPException(status_code=404, detail="node not found")
    node.enabled = not node.enabled
    db.commit()
    logger.info("Node %s enabled=%s", node.name, node.enabled)
    return {"id": node.id, "name": node.name, "enabled": node.enabled}
