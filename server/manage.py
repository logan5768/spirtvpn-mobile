#!/usr/bin/env python3
"""CLI for managing provision codes and nodes.

Usage:
    python manage.py create_code              # random 8-digit code
    python manage.py create_code --label vip
    python manage.py list_codes
    python manage.py add_node                 # interactive
    python manage.py list_nodes
"""

import argparse
import os
import random
import sys

import bcrypt

sys.path.insert(0, os.path.dirname(__file__))

from app.config import settings  # noqa: E402
from app.database import Base, SessionLocal, engine  # noqa: E402
from app.models import Activation, Code, Node  # noqa: E402


def _ensure_db():
    db_url = settings.database_url
    if db_url.startswith("sqlite"):
        db_path = db_url.replace("sqlite:///", "")
        db_dir = os.path.dirname(db_path)
        if db_dir:
            os.makedirs(db_dir, exist_ok=True)
    Base.metadata.create_all(bind=engine)


def create_code(label=None):
    _ensure_db()
    plain_code = "".join([str(random.randint(0, 9)) for _ in range(8)])
    hashed = bcrypt.hashpw(plain_code.encode(), bcrypt.gensalt()).decode()

    db = SessionLocal()
    try:
        row = Code(code_hash=hashed, label=label)
        db.add(row)
        db.commit()
        db.refresh(row)
        print(f"CODE: {plain_code}  (label={label or '-'}, id={row.id})")
    finally:
        db.close()


def list_codes():
    _ensure_db()
    db = SessionLocal()
    try:
        codes = db.query(Code).order_by(Code.created_at.desc()).all()
        if not codes:
            print("No codes.")
            return
        print(f"{'ID':<38} {'Label':<20} {'Activations'}")
        print("-" * 70)
        for c in codes:
            print(f"{c.id:<38} {(c.label or '-'):<20} {c.activation_count}")
    finally:
        db.close()


def add_node(name, h2_host, h2_sni, marz_url, marz_user, marz_pass,
             ygg_host, h2_port=443, ygg_port=1080, service_id=1):
    _ensure_db()
    db = SessionLocal()
    try:
        node = Node(
            name=name,
            hysteria2_host=h2_host,
            hysteria2_port=h2_port,
            hysteria2_sni=h2_sni,
            marzneshin_url=marz_url,
            marzneshin_user=marz_user,
            marzneshin_pass=marz_pass,
            marzneshin_service_id=service_id,
            ygg_proxy_host=ygg_host,
            ygg_proxy_port=ygg_port,
        )
        db.add(node)
        db.commit()
        db.refresh(node)
        print(f"Node added: {node.name} (id={node.id})")
    finally:
        db.close()


def list_nodes():
    _ensure_db()
    db = SessionLocal()
    try:
        nodes = db.query(Node).all()
        if not nodes:
            print("No nodes.")
            return
        print(f"{'ID':<38} {'Name':<12} {'Enabled':<9} {'Users':<7} {'H2 Host':<20} {'Ygg Proxy'}")
        print("-" * 110)
        for n in nodes:
            print(f"{n.id:<38} {n.name:<12} {str(n.enabled):<9} {n.user_count:<7} {n.hysteria2_host:<20} [{n.ygg_proxy_host}]:{n.ygg_proxy_port}")
    finally:
        db.close()


def main():
    parser = argparse.ArgumentParser(description="VPN Provision CLI")
    sub = parser.add_subparsers(dest="command")

    p = sub.add_parser("create_code")
    p.add_argument("--label", default=None)

    sub.add_parser("list_codes")

    p = sub.add_parser("add_node")
    p.add_argument("--name", required=True)
    p.add_argument("--h2-host", required=True, help="Hysteria2 host (e.g. spirtvpn.ru)")
    p.add_argument("--h2-sni", required=True, help="TLS SNI")
    p.add_argument("--h2-port", type=int, default=443)
    p.add_argument("--marz-url", required=True, help="Marzneshin API URL (e.g. https://localhost:8000)")
    p.add_argument("--marz-user", required=True)
    p.add_argument("--marz-pass", required=True)
    p.add_argument("--service-id", type=int, default=1)
    p.add_argument("--ygg-host", required=True, help="Yggdrasil SOCKS5 proxy IPv6")
    p.add_argument("--ygg-port", type=int, default=1080)

    sub.add_parser("list_nodes")

    args = parser.parse_args()

    if args.command == "create_code":
        create_code(label=args.label)
    elif args.command == "list_codes":
        list_codes()
    elif args.command == "add_node":
        add_node(
            name=args.name,
            h2_host=args.h2_host,
            h2_sni=args.h2_sni,
            h2_port=args.h2_port,
            marz_url=args.marz_url,
            marz_user=args.marz_user,
            marz_pass=args.marz_pass,
            service_id=args.service_id,
            ygg_host=args.ygg_host,
            ygg_port=args.ygg_port,
        )
    elif args.command == "list_nodes":
        list_nodes()
    else:
        parser.print_help()


if __name__ == "__main__":
    main()
