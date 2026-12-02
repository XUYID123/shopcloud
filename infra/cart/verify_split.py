"""Exercise cart migration and signed order delivery in a disposable local Compose project."""
from contextlib import contextmanager
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import time
import uuid
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "infra/quality"))
from gate import isolated_env


@contextmanager
def fault_proxy(cart_port):
    """Reject the first delivery and discard the first successful cart acknowledgement."""
    attempts = []

    class Proxy(BaseHTTPRequestHandler):
        def do_PUT(self):
            body = self.rfile.read(int(self.headers["Content-Length"]))
            if self.headers.get("X-Trace-Id") != "cart-split-test" or not self.path.startswith("/internal/v1/cart/deductions/"):
                self.send_error(400)
                return
            attempts.append(self.path)
            if len(attempts) == 1:
                self.send_error(503)
                return
            upstream = HTTPConnection("127.0.0.1", cart_port, timeout=5)
            try:
                headers = {name: self.headers[name] for name in ("Content-Type", "X-Internal-Token", "X-Trace-Id")}
                upstream.request("PUT", self.path, body, headers)
                result = upstream.getresponse()
                payload = result.read()
                if result.status == 200 and len(attempts) == 2:
                    self.send_error(504)
                    return
                self.send_response(result.status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
            finally:
                upstream.close()

    with ThreadingHTTPServer(("127.0.0.1", 0), Proxy) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server.server_port
            if len(attempts) != 3 or len(set(attempts)) != 1:
                raise RuntimeError("Expected three deliveries of one immutable deduction")
        finally:
            server.shutdown()
            thread.join()


def check_pending_upgrade(sql):
    schema = "old_cart_fixture"
    migrations = ROOT / "shop-order/src/main/resources/db/migration"
    for version in range(2, 6):
        sql(next(migrations.glob(f"V{version}__*.sql")).read_text(), schema)
    quote, order = str(uuid.uuid4()), str(uuid.uuid4())
    sql(f"""
        INSERT INTO checkout_quote (quote_id,user_id,address_id,address_snapshot,item_snapshot,currency,
            goods_amount_fen,freight_amount_fen,payable_amount_fen,total_weight_gram,price_hash,freight_rule_version,expires_at)
        VALUES ('{quote}',1,1,'{{}}','[]','CNY',100,0,100,500,REPEAT('a',64),'v1',CURRENT_TIMESTAMP);
        INSERT INTO order_main (order_no,user_id,quote_id,idempotency_key,request_hash,order_status,inventory_status,
            payment_status,currency,goods_amount_fen,freight_amount_fen,payable_amount_fen,total_weight_gram,address_snapshot,item_snapshot)
        VALUES ('{order}',1,'{quote}','test',REPEAT('a',64),'UNPAID','RESERVED','NONE','CNY',100,0,100,500,'{{}}','[]');
        INSERT INTO order_cart_cleanup(order_no) VALUES ('{order}');
        """, schema)
    sql((migrations / "V6__cart_cleanup_delivery.sql").read_text(), schema)
    pending = sql("SELECT order_no FROM order_cart_cleanup WHERE completed_at IS NULL "
                  "AND available_at<=CURRENT_TIMESTAMP(3);", schema)
    if pending.strip() != order:
        raise RuntimeError("Legacy pending cleanup is not eligible after V6")


def run_outages(compose, env, port, sql, openssl):
    user, sku = 924001, 712
    sql(f"INSERT INTO cart_owner VALUES({user}); INSERT INTO cart_item VALUES({user},{sku},5);", "flour_cart")
    key = ROOT / "infra/security/test-fixtures/internal-test-private.pem"

    def encoded(value):
        return base64.urlsafe_b64encode(json.dumps(value, separators=(",", ":")).encode()).rstrip(b"=")

    def call(method, path, body=None, monitor=False):
        now = int(time.time())
        if monitor:
            claims = dict(iss="shop-monitoring", sub="shop-monitoring", aud=["shop-cart"],
                          scope="cart:metrics:read", method=method, path=path,
                          jti=str(uuid.uuid4()), iat=now, exp=now+45)
        else:
            claims = dict(iss="shop-gateway", sub=str(user), aud=["shop-cart"], userId=str(user), kind="user",
                          permissionsDigest=hashlib.sha256(b"14:cart:write:own").hexdigest(), method=method, path=path,
                          queryHash=hashlib.sha256(b"").hexdigest(), jti=str(uuid.uuid4()), iat=now, exp=now+45)
        unsigned = encoded({"alg":"RS256","typ":"shop-service+jwt" if monitor else "shop-internal+jwt"}) + b"." + encoded(claims)
        signed = subprocess.check_output([openssl, "dgst", "-sha256", "-sign", str(key)], input=unsigned)
        jwt = (unsigned + b"." + base64.urlsafe_b64encode(signed).rstrip(b"=")).decode()
        request = Request(f"http://127.0.0.1:{port}" + path, method=method,
                          data=json.dumps(body).encode() if body is not None else None,
                          headers={"X-Internal-Token":jwt, "Content-Type":"application/json"})
        try:
            with urlopen(request, timeout=10) as response:
                return response.status, response.read().decode()
        except HTTPError as failure:
            return failure.code, failure.read().decode()

    def reported_quantity(expected):
        code, value = call("GET", "/api/v1/cart/items")
        if code != 200 or json.loads(value)["data"][0]["quantity"] != expected:
            raise RuntimeError(f"Expected HTTP 200 with quantity {expected}, got {code}")

    def compose_run(*args):
        subprocess.run([*compose,*args], env=env, check=True)

    reported_quantity(5)
    compose_run("kill", "redis-cache")
    reported_quantity(5)
    raw = ((int(time.time()*1000) << 16 | 0x7000) << 64) | (0x8000000000000000 | secrets.randbits(62))
    adjustment = {"requestId":str(uuid.UUID(int=raw)), "delta":-1}
    path = f"/api/v1/cart/items/{sku}/adjustments"
    if call("POST", path, adjustment)[0] != 200:
        raise RuntimeError("Redis outage prevented a MySQL write")
    reported_quantity(4)
    if sql("SELECT COUNT(*) FROM cart_cache_invalidation;", "flour_cart").strip() != "1":
        raise RuntimeError("Redis outage did not leave a durable invalidation")
    interrupted = subprocess.Popen([*compose, "exec", "-T", "mysql-product", "sh", "-c",
        'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -BN --unbuffered flour_cart'],
        env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    try:
        interrupted.stdin.write(f"START TRANSACTION; UPDATE cart_item SET quantity=99 WHERE user_id={user} AND sku_id={sku};"
                                "SELECT 'LOCKED'; DO SLEEP(15); COMMIT;".encode())
        interrupted.stdin.close()
        if interrupted.stdout.readline().strip() != b"LOCKED":
            raise RuntimeError("Could not stage the uncommitted MySQL transaction")
        compose_run("kill", "mysql-product")
    finally:
        if interrupted.poll() is None:
            interrupted.terminate()
        interrupted.wait(timeout=20)
    if call("GET", "/api/v1/cart/items")[0] != 503 or call("POST", path, adjustment)[0] != 503:
        raise RuntimeError("Concurrent Redis and database outage must report dependency failure")
    compose_run("up", "-d", "--wait", "mysql-product", "redis-cache")
    for service, port_in_container, setting in (("mysql-product", "3306", "SHOP_CART_MYSQL_PORT"),
                                                ("redis-cache", "6379", "SHOP_CACHE_REDIS_PORT")):
        binding = subprocess.check_output([*compose, "port", service, port_in_container], env=env, text=True).strip()
        if binding != "127.0.0.1:" + env[setting]:
            raise RuntimeError(f"The published {service} port changed while the cart process was running")
    for _ in range(45):
        status, _ = call("GET", "/api/v1/cart/items")
        if status == 200 and sql("SELECT COUNT(*) FROM cart_cache_invalidation;", "flour_cart").strip() == "0":
            break
        time.sleep(1)
    else:
        raise RuntimeError("Invalidation did not converge after restarting Redis and MySQL")
    code, ack = call("POST", path, adjustment)
    if code != 200 or json.loads(ack)["data"]["quantity"] != 4:
        raise RuntimeError("A committed request replay did not return the previously persisted result")
    reported_quantity(4)
    code, metrics = call("GET", "/internal/v1/cart/metrics", monitor=True)
    if code != 200 or "cart_cache_pending 0" not in metrics or "cart_http_read_seconds_bucket" not in metrics:
        raise RuntimeError("Protected cart metrics did not expose queue and HTTP measurements")
    print("Redis and MySQL process outages, committed replay and metrics verified.")


def verify(maven, repo, outages=None):
    env = isolated_env()
    env.pop("DOCKER_HOST", None)
    env.pop("DOCKER_CONTEXT", None)
    endpoint = subprocess.check_output(["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"],
                                       env=env, text=True).strip()
    if not endpoint.startswith(("unix:///", "npipe:////./pipe/")):
        raise RuntimeError("Select a local Docker context")
    env.update(HARNESS_DB_PASSWORD=secrets.token_hex(16), HARNESS_REDIS_PASSWORD=secrets.token_hex(16))
    project = "cart-split-" + uuid.uuid4().hex[:12]
    compose = ["docker", "compose", "-p", project, "--env-file", os.devnull, "-f", "infra/quality/compose.yaml"]
    def sql(statement, schema="flour_product"):
        return subprocess.check_output([*compose, "exec", "-T", "mysql-product", "sh", "-c",
            'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot -BN "$1"', "mysql", schema],
            input=statement.encode(), env=env).decode()

    def test(modules, cases):
        command = [maven, "-B", "-ntp", "-pl", modules, "-am", "-Dtest=" + cases,
                   "-Dsurefire.failIfNoSpecifiedTests=false", "test"]
        if repo:
            command[1:1] = ["-o", "-Dmaven.repo.local=" + str(Path(repo).resolve())]
        subprocess.run(command, env=env, check=True)

    cart = None
    os.chdir(ROOT)
    (ROOT / "target").mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=ROOT / "target") as scratch:
        if outages:
            # Docker can change dynamically published ports when a killed container starts again.
            with socket.socket() as mysql_probe, socket.socket() as redis_probe:
                mysql_probe.bind(("127.0.0.1", 0))
                redis_probe.bind(("127.0.0.1", 0))
                mysql_port = mysql_probe.getsockname()[1]
                redis_port = redis_probe.getsockname()[1]
            overrides = Path(scratch) / "crash-ports.yaml"
            overrides.write_text(f'services:\n  mysql-product:\n    ports: !override ["127.0.0.1:{mysql_port}:3306"]\n'
                                 f'  redis-cache:\n    ports: !override ["127.0.0.1:{redis_port}:6379"]\n', encoding="utf-8")
            compose += ["-f", str(overrides)]
        try:
            subprocess.run([*compose, "up", "-d", "--wait", "mysql-product", "redis-cache", "redis-security", "redis-guest"], env=env, check=True)
            for schema in ("flour_cart", "flour_order", "old_cart_fixture"):
                sql(f"CREATE DATABASE {schema}; GRANT ALL ON {schema}.* TO 'harness'@'%';")
            for service, port, prefixes in (("mysql-product", "3306", ["SHOP_CART_MYSQL","SHOP_ORDER_MYSQL","SHOP_PRODUCT_MYSQL"]),
                                           ("redis-cache", "6379", ["SHOP_CACHE_REDIS"]),
                                           ("redis-security", "6379", ["SHOP_GATEWAY_REDIS"]),
                                           ("redis-guest", "6379", ["SHOP_GUEST_CART_REDIS"])):
                binding = subprocess.check_output([*compose, "port", service, port], env=env, text=True).strip()
                host, number = binding.rsplit(":", 1)
                if host != "127.0.0.1" or not number.isdecimal():
                    raise RuntimeError("Expected a loopback test binding")
                for prefix in prefixes:
                    env.update({prefix+"_HOST":host, prefix+"_PORT":number, prefix+"_USER":"harness",
                                prefix+"_PASSWORD":env["HARNESS_DB_PASSWORD" if port=="3306" else "HARNESS_REDIS_PASSWORD"]})
            env.update(SHOP_GUEST_CART_ENABLED="true", SHOP_CART_RETIREMENT_ENABLED="true",
                       SHOP_GUEST_CART_COOKIE_KEY=base64.b64encode(secrets.token_bytes(32)).decode())
            if outages is None:
                test("shop-cache,shop-cart,shop-product,shop-gateway",
                     "CartIntegrationTests,ShopCartApplicationTests,GatewayRoutingTests,GatewayAuthenticationTests,CartCallerIntegrationTests,"
                     "SafeCacheIntegrationTests,SafeCacheAutoConfigurationTests,CacheDependencyExecutorTests")
                sql((ROOT/"shop-order/src/main/resources/db/migration/V1__create_cart_tables.sql").read_text() +
                    "INSERT INTO cart_owner VALUES(924001); INSERT INTO cart_item VALUES(924001,712,5);", "old_cart_fixture")
                check_pending_upgrade(sql)
                export = sql((ROOT/"infra/cart/export.sql").read_text(), "old_cart_fixture")
                script = subprocess.check_output([sys.executable, "infra/cart/import_sql.py"], input=export.encode()).decode()
                for _ in range(2):
                    sql(script)
            report = next((ROOT/"shop-cart/target/surefire-reports").glob("TEST-*CartIntegrationTests.xml"))
            props = {p.get("name"): p.get("value") for p in ET.parse(report).findall(".//property")}
            cp = props["java.class.path"].replace("\\","/")
            args = Path(scratch)/"cart.args"
            args.write_text('-cp\n"' + cp + '"\norg.spring.shopcart.ShopCartApplication\n', encoding="utf-8")
            with socket.socket() as probe:
                probe.bind(("127.0.0.1",0))
                port = probe.getsockname()[1]
            java = Path(props["java.home"]) / "bin" / ("java.exe" if os.name == "nt" else "java")
            flags = ["--shop.cart.cache.invalidation.poll-enabled=true", "--shop.cart.metrics.enabled=true",
                     "--shop.cart.metrics.public-key=file:../infra/security/test-fixtures/internal-test-public.pem"] if outages else []
            cart = subprocess.Popen([str(java),"@"+str(args),"--spring.profiles.active=test",
                                     "--server.address=127.0.0.1","--server.port="+str(port), *flags],
                                    cwd=ROOT/"shop-cart", env=env)
            for _ in range(120):
                if cart.poll() is not None:
                    raise RuntimeError("Cart process exited")
                try:
                    with socket.create_connection(("127.0.0.1",port),timeout=1):
                        break
                except OSError:
                    time.sleep(1)
            else:
                raise RuntimeError("Cart startup timed out")
            if outages:
                run_outages(compose, env, port, sql, outages)
            else:
                with fault_proxy(port) as proxy_port:
                    env["HARNESS_CART_HTTP_PORT"] = str(proxy_port)
                    test("shop-order", "OrderCartCleanupIntegrationTests,ShopOrderApplicationTests,CheckoutQuoteServiceTests")
                if sql("SELECT quantity FROM cart_item WHERE user_id=924001 AND sku_id=712;", "flour_cart").strip() != "3":
                    raise RuntimeError("Lost acknowledgement caused a missed or repeated deduction")
                print("Migration replay and real signed order-to-cart replay verified (5 -> 3).")
        finally:
            if cart is not None:
                cart.terminate()
                cart.wait(timeout=30)
            subprocess.run([*compose, "down", "--volumes"], env=env, check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--maven", default="mvn.cmd" if os.name=="nt" else "mvn")
    parser.add_argument("--maven-repo")
    parser.add_argument("--outages-only", metavar="OPENSSL",
                        help="Use compiled cart test classpath for the disposable Redis/MySQL crash drill")
    args = parser.parse_args()
    verify(args.maven, args.maven_repo, args.outages_only)
