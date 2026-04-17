#!/bin/bash
# Start the provision server
# Usage: ./run.sh
# For production: use --host 0.0.0.0 and put behind nginx with HTTPS

set -e

cd "$(dirname "$0")"

# Create venv if not exists
if [ ! -d "venv" ]; then
    echo "Creating virtual environment..."
    python3 -m venv venv
fi

source venv/bin/activate

# Install dependencies
pip install -q -r requirements.txt

# Copy .env if not exists
if [ ! -f ".env" ]; then
    cp .env.example .env
    echo "Created .env from .env.example — please edit it with your server details!"
    exit 1
fi

echo "Starting provision server on port 8000..."
uvicorn app.main:app --host 0.0.0.0 --port 8000 --reload
