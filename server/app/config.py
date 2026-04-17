"""Application configuration loaded from environment variables."""

from pydantic_settings import BaseSettings


class Settings(BaseSettings):
    database_url: str = "sqlite:///./data/provision.db"

    # Yggdrasil public peers (shared across all nodes)
    yggdrasil_peers: str = ""  # comma-separated

    # Admin token for node management endpoints
    admin_token: str = "changeme"

    # Rate limiting
    rate_limit: str = "5/10minutes"

    model_config = {"env_file": ".env", "env_file_encoding": "utf-8"}


settings = Settings()
