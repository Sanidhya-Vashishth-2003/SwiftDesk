FROM python:3.11-slim

WORKDIR /app
RUN pip install --no-cache-dir fastapi uvicorn wsproto

COPY swiftdesk/relay_server.py swiftdesk/relay_server.py
COPY swiftdesk/__init__.py swiftdesk/__init__.py
COPY run_relay.py run_relay.py

EXPOSE 8765
CMD ["sh", "-c", "python run_relay.py --host 0.0.0.0 --port ${PORT:-8765}"]
