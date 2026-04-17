"""Marzneshin API client — creates users, fetches subscription configs."""

import base64
import logging
import re
from datetime import datetime, timedelta, timezone
from urllib.parse import unquote

import requests
import urllib3

urllib3.disable_warnings(urllib3.exceptions.InsecureRequestWarning)

logger = logging.getLogger(__name__)

# Token cache per node: node_id -> (token, expires_at)
_token_cache: dict[str, tuple[str, datetime]] = {}


def _get_token(node) -> str | None:
    """Get or refresh Marzneshin auth token for a node."""
    cached = _token_cache.get(node.id)
    if cached:
        token, expires_at = cached
        if datetime.now() < expires_at:
            return token

    url = f"{node.marzneshin_url}/api/admins/token"
    try:
        resp = requests.post(
            url,
            data={"username": node.marzneshin_user, "password": node.marzneshin_pass},
            headers={"Content-Type": "application/x-www-form-urlencoded"},
            verify=False,
            timeout=10,
        )
        resp.raise_for_status()
        token = resp.json()["access_token"]
        _token_cache[node.id] = (token, datetime.now() + timedelta(hours=23))
        return token
    except Exception as e:
        logger.error("Marzneshin auth failed for node %s: %s", node.name, e)
        return None


def create_user(node, days: int = 30, label: str = "") -> dict | None:
    """
    Create a Hysteria2 user in Marzneshin on the given node.

    Returns dict with 'username' and 'subscription_url', or None on error.
    """
    token = _get_token(node)
    if not token:
        return None

    username = f"spirt_{int(datetime.now().timestamp())}"

    expire_date = (datetime.now(timezone.utc) + timedelta(days=days)).strftime(
        "%Y-%m-%dT%H:%M:%S"
    )

    data = {
        "username": username,
        "service_ids": [node.marzneshin_service_id],
        "expire_date": expire_date,
        "expire_strategy": "fixed_date",
        "data_limit": 0,
        "data_limit_reset_strategy": "no_reset",
        "status": "active",
        "note": label,
    }

    try:
        resp = requests.post(
            f"{node.marzneshin_url}/api/users",
            headers={
                "Authorization": f"Bearer {token}",
                "Content-Type": "application/json",
            },
            json=data,
            verify=False,
            timeout=15,
        )
        resp.raise_for_status()
        user_data = resp.json()
        logger.info("Created Marzneshin user %s on node %s", username, node.name)
        return user_data
    except Exception as e:
        logger.error("Failed to create user on node %s: %s", node.name, e)
        return None


def get_hysteria2_auth(node, subscription_url: str) -> str | None:
    """
    Fetch the subscription URL and parse the hysteria2:// URI to extract auth.

    subscription_url is relative like '/sub/xxx/'. We prepend the node's
    marzneshin_url to build the full URL.
    """
    full_url = f"{node.marzneshin_url}{subscription_url}"

    try:
        resp = requests.get(full_url, verify=False, timeout=10)
        resp.raise_for_status()
        content = resp.text.strip()

        # Marzneshin may return base64-encoded subscription
        try:
            decoded = base64.b64decode(content).decode("utf-8")
            content = decoded
        except Exception:
            pass  # not base64, use as-is

        # Look for hysteria2://AUTH@HOST:PORT?... line
        for line in content.strip().splitlines():
            line = line.strip()
            if line.startswith("hysteria2://"):
                match = re.match(r"hysteria2://([^@]+)@", line)
                if match:
                    auth = unquote(match.group(1))
                    logger.info("Extracted hysteria2 auth from subscription")
                    return auth

        logger.error("No hysteria2:// URI found in subscription response")
        return None

    except Exception as e:
        logger.error("Failed to fetch subscription: %s", e)
        return None
