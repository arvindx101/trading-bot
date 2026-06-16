#!/usr/bin/env bash
# Oracle Cloud Ubuntu 22.04 — one-shot setup for the trading bot
# Usage: bash server_setup.sh <github-repo-url>
# Example: bash server_setup.sh https://github.com/arvindx101/trading-bot.git
set -euo pipefail

REPO_URL="${1:-}"
INSTALL_DIR="/home/ubuntu/trading_bot"
SERVICE_NAME="trading-bot"

if [ -z "$REPO_URL" ]; then
    echo "Usage: bash server_setup.sh <github-repo-url>"
    exit 1
fi

echo "==> Updating system packages…"
sudo apt-get update -q
sudo apt-get install -y -q python3.11 python3.11-venv python3-pip git

# Ensure python3 points to 3.11
sudo update-alternatives --install /usr/bin/python3 python3 /usr/bin/python3.11 1

echo "==> Cloning repo into $INSTALL_DIR…"
if [ -d "$INSTALL_DIR" ]; then
    echo "    Directory exists — pulling latest changes."
    git -C "$INSTALL_DIR" pull
else
    git clone "$REPO_URL" "$INSTALL_DIR"
fi

echo "==> Creating .env file (fill in your API keys)…"
if [ ! -f "$INSTALL_DIR/.env" ]; then
    cp "$INSTALL_DIR/.env.example" "$INSTALL_DIR/.env"
    echo ""
    echo "  *** ACTION REQUIRED: edit $INSTALL_DIR/.env and add your API keys ***"
    echo "  Run: nano $INSTALL_DIR/.env"
    echo ""
else
    echo "    .env already exists — skipping."
fi

echo "==> Installing systemd service…"
sudo cp "$INSTALL_DIR/deploy/trading-bot.service" /etc/systemd/system/${SERVICE_NAME}.service
sudo systemctl daemon-reload
sudo systemctl enable ${SERVICE_NAME}.service

echo "==> Configuring logrotate…"
sudo tee /etc/logrotate.d/trading-bot > /dev/null <<'EOF'
/home/ubuntu/trading_bot/trading_bot.log {
    daily
    rotate 14
    compress
    missingok
    notifempty
    copytruncate
}
EOF

echo ""
echo "==> Setup complete!"
echo ""
echo "Next steps:"
echo "  1. Fill in API keys:  nano $INSTALL_DIR/.env"
echo "  2. Start the bot:     sudo systemctl start ${SERVICE_NAME}"
echo "  3. Check status:      sudo systemctl status ${SERVICE_NAME}"
echo "  4. Watch logs:        tail -f $INSTALL_DIR/trading_bot.log"
echo ""
echo "The service is enabled and will auto-restart on reboot."
