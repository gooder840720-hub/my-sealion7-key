#!/usr/bin/env bash
# INFINITY AUTO 조회 서버 설치 (Ubuntu, root로 실행). SOC와 주행거리만 읽습니다.
set -euo pipefail
[ "$(id -u)" = 0 ] || { echo "root로 실행하세요."; exit 1; }
D=/opt/bydsoc

# 다른 프로그램이 80/443을 쓰면 건드리지 않고 중단
BUSY=$(ss -ltnpH '( sport = :80 or sport = :443 )' | grep -v '"caddy"' || true)
if [ -n "$BUSY" ]; then echo "80/443 포트를 이미 사용 중이라 중단합니다:"; echo "$BUSY"; exit 1; fi

apt-get update -y
apt-get install -y curl openssl caddy
id bydsoc >/dev/null 2>&1 || useradd --system --no-create-home --shell /usr/sbin/nologin bydsoc
mkdir -p $D/bin
curl -LsSf https://astral.sh/uv/install.sh | env UV_INSTALL_DIR=$D/bin UV_NO_MODIFY_PATH=1 sh
export UV_PYTHON_INSTALL_DIR=$D/python
$D/bin/uv venv --clear --python 3.13 $D/venv
$D/bin/uv pip install --python $D/venv/bin/python pybyd

cat > $D/server.py <<'PY'
import asyncio, hmac, json, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from pybyd import BydClient, BydConfig

with open("/opt/bydsoc/config.json", encoding="utf-8") as f:
    CONF = json.load(f)
CACHE_SECONDS, RETRY_SECONDS = 600, 60
lock = threading.Lock()
cache = {"data": None, "at": 0.0, "tried": 0.0, "error": None}


async def fetch():
    config = BydConfig(username=CONF["username"], password=CONF["password"],
                       base_url="https://dilinkappoversea-kr-ali.byd.auto",
                       country_code="KR", language="ko", time_zone="Asia/Seoul")
    async with BydClient(config) as client:
        await client.login()
        vehicles = await client.get_vehicles()
        data = await client.get_vehicle_realtime(vehicles[0].vin)
    soc = data.elec_percent
    distance = (getattr(data, "endurance_mileage_v2", None)
                or getattr(data, "endurance_mileage", None))
    if not soc or not distance:
        raise ValueError("empty vehicle data")
    return {"soc": round(float(soc)), "range": round(float(distance))}


def status(force):
    with lock:
        now = time.time()
        stale = now - cache["at"] >= (RETRY_SECONDS if force else CACHE_SECONDS)
        if stale and now - cache["tried"] >= RETRY_SECONDS:
            cache["tried"] = now
            try:
                cache.update(data=asyncio.run(asyncio.wait_for(fetch(), 60)), at=time.time(), error=None)
            except Exception as error:  # 마지막 정상값은 유지
                cache["error"] = type(error).__name__
                print("fetch failed:", type(error).__name__, error, flush=True)
        if cache["data"] is None:
            return 502, {"error": cache["error"] or "no data yet"}
        return 200, dict(cache["data"], time=int(cache["at"]), error=cache["error"])


class Handler(BaseHTTPRequestHandler):
    timeout = 90

    def do_GET(self):
        path, _, query = self.path.partition("?")
        key = self.headers.get("X-Key", "").encode("latin-1", "replace")
        if path != "/status" or not hmac.compare_digest(key, CONF["key"].encode()):
            code, body = 404, {}
        else:
            code, body = status(query == "force=1")
        payload = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    ThreadingHTTPServer(("127.0.0.1", 8765), Handler).serve_forever()
PY

read -rp "조회 전용 BYD 계정: " U
read -rsp "비밀번호(화면에 안 보임): " P; echo
KEY=$(openssl rand -hex 24)
U="$U" P="$P" K="$KEY" $D/venv/bin/python -c 'import json,os; json.dump({"username":os.environ["U"].strip(),"password":os.environ["P"],"key":os.environ["K"]},open("/opt/bydsoc/config.json","w"))'
chown bydsoc:bydsoc $D/config.json; chmod 600 $D/config.json
chmod -R a+rX $D/python $D/venv; chmod a+rx $D; chmod a+r $D/server.py

cat > /etc/systemd/system/bydsoc.service <<'UNIT'
[Unit]
Description=INFINITY AUTO vehicle status
After=network-online.target
Wants=network-online.target
[Service]
User=bydsoc
ExecStart=/opt/bydsoc/venv/bin/python /opt/bydsoc/server.py
Restart=on-failure
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable bydsoc
systemctl restart bydsoc

IP=$(curl -4 -fsS https://api.ipify.org)
HOST="$(echo "$IP" | tr . -).sslip.io"
[ -f /etc/caddy/Caddyfile.before-bydsoc ] || cp /etc/caddy/Caddyfile /etc/caddy/Caddyfile.before-bydsoc 2>/dev/null || true
printf '%s {\n    reverse_proxy 127.0.0.1:8765\n}\n' "$HOST" > /etc/caddy/Caddyfile
if ufw status 2>/dev/null | grep -q "Status: active"; then ufw allow 80/tcp; ufw allow 443/tcp; fi
systemctl enable caddy
systemctl restart caddy

echo "인증서 발급을 기다리는 중..."; sleep 20
echo "----- 시험 결과 -----"
curl -sS -m 90 -H "X-Key: $KEY" "https://$HOST/status" || echo "접속 실패 (클라우드 방화벽에서 80/443을 열어주세요)"
echo
echo "---------------------"
echo "주소: https://$HOST/status"
echo "비밀키: $KEY"
echo "비밀키는 남에게 보여주지 마세요."
