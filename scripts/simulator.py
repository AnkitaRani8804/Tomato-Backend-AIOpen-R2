#!/usr/bin/env python3
"""
G2 Load Simulator for Tomato Live.

Spawns 100 riders (capacity=2), 10 restaurants, and 50 customers via POST /api/eval/actors,
runs 100 rider loops (5s GPS pings + offer polling/accepting), drives 300 orders over 2 minutes
through payment webhook -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED, and prints a summary report.

Usage:
    python scripts/simulator.py --base-url http://localhost:8080 --webhook-secret whsec_aiopen_r2_test
"""

from __future__ import annotations

import argparse
import asyncio
import hashlib
import hmac
import json
import random
import statistics
import time
import uuid
from dataclasses import dataclass, field
from typing import Dict, List, Optional

import httpx

BASE_LAT = 12.9716
BASE_LNG = 77.5946


@dataclass
class RiderState:
    id: str
    token: str
    capacity: int
    lat: float
    lng: float
    active_orders: set[str] = field(default_factory=set)
    max_observed_load: int = 0


@dataclass
class OrderTrack:
    id: str
    restaurant_id: str
    restaurant_token: str
    pickup_lat: float
    pickup_lng: float
    dropoff_lat: float
    dropoff_lng: float
    rider_id: Optional[str] = None
    delivered: bool = False
    assignments: set[str] = field(default_factory=set)


@dataclass
class Stats:
    latencies_ms: List[float] = field(default_factory=list)
    errors: int = 0
    double_assignments: int = 0
    capacity_violations: int = 0
    delivered_count: int = 0
    created_count: int = 0

    def record_latency(self, ms: float) -> None:
        self.latencies_ms.append(ms)

    def percentile(self, p: float) -> float:
        if not self.latencies_ms:
            return 0.0
        sorted_vals = sorted(self.latencies_ms)
        idx = int(round((p / 100.0) * (len(sorted_vals) - 1)))
        return sorted_vals[idx]


def sign_webhook(secret: str, raw_body: str) -> str:
    ts = int(time.time())
    signed_payload = f"{ts}.{raw_body}".encode("utf-8")
    sig = hmac.new(secret.encode("utf-8"), signed_payload, hashlib.sha256).hexdigest()
    return f"t={ts},v1={sig}"


async def timed_request(
    client: httpx.AsyncClient,
    stats: Stats,
    method: str,
    url: str,
    **kwargs,
) -> Optional[httpx.Response]:
    start = time.perf_counter()
    try:
        resp = await client.request(method, url, **kwargs)
        stats.record_latency((time.perf_counter() - start) * 1000.0)
        return resp
    except Exception:
        stats.record_latency((time.perf_counter() - start) * 1000.0)
        stats.errors += 1
        return None


def move_towards(lat: float, lng: float, target_lat: float, target_lng: float, step: float = 0.002) -> tuple[float, float]:
    dlat = target_lat - lat
    dlng = target_lng - lng
    dist = (dlat * dlat + dlng * dlng) ** 0.5
    if dist <= step or dist == 0:
        return target_lat, target_lng
    ratio = step / dist
    return lat + dlat * ratio, lng + dlng * ratio


async def rider_loop(
    client: httpx.AsyncClient,
    rider: RiderState,
    orders: Dict[str, OrderTrack],
    stats: Stats,
    stop_event: asyncio.Event,
) -> None:
    headers = {"Authorization": f"Bearer {rider.token}"}
    while not stop_event.is_set():
        # Move slightly toward first active order if any
        active_order = next((orders[oid] for oid in list(rider.active_orders) if oid in orders), None)
        if active_order:
            rider.lat, rider.lng = move_towards(rider.lat, rider.lng, active_order.dropoff_lat, active_order.dropoff_lng)
        else:
            rider.lat += random.uniform(-0.0004, 0.0004)
            rider.lng += random.uniform(-0.0004, 0.0004)

        loc_payload = {
            "lat": rider.lat,
            "lng": rider.lng,
            "heading": random.uniform(0, 360),
            "speedMps": 5.5,
            "activeOrderId": active_order.id if active_order else None,
        }
        await timed_request(client, stats, "POST", f"/api/riders/{rider.id}/location", json=loc_payload, headers=headers)

        # Poll & accept offers
        offers_resp = await timed_request(client, stats, "GET", f"/api/riders/{rider.id}/offers", headers=headers)
        if offers_resp is not None and offers_resp.status_code == 200:
            offers = offers_resp.json().get("offers", [])
            for offer in offers:
                offer_id = offer.get("offer_id")
                order_id = offer.get("order_id")
                if not offer_id or not order_id:
                    continue
                acc_resp = await timed_request(
                    client,
                    stats,
                    "POST",
                    f"/api/riders/{rider.id}/offers/{offer_id}/accept",
                    headers=headers,
                )
                if acc_resp is not None and acc_resp.status_code == 200:
                    rider.active_orders.add(order_id)
                    rider.max_observed_load = max(rider.max_observed_load, len(rider.active_orders))
                    if len(rider.active_orders) > rider.capacity:
                        stats.capacity_violations += 1
                    track = orders.get(order_id)
                    if track:
                        track.assignments.add(rider.id)
                        if len(track.assignments) > 1:
                            stats.double_assignments += 1
                        track.rider_id = rider.id

        # Advance active orders: READY -> PICKED_UP -> DELIVERED
        for oid in list(rider.active_orders):
            track = orders.get(oid)
            if not track or track.delivered:
                rider.active_orders.discard(oid)
                continue
            r_pick = await timed_request(
                client, stats, "POST", f"/api/orders/{oid}/status",
                json={"status": "PICKED_UP", "note": "simulator pickup"},
                headers=headers,
            )
            if r_pick is not None and r_pick.status_code in (200, 409):
                r_del = await timed_request(
                    client, stats, "POST", f"/api/orders/{oid}/status",
                    json={"status": "DELIVERED", "note": "simulator delivered"},
                    headers=headers,
                )
                if r_del is not None and r_del.status_code == 200:
                    track.delivered = True
                    rider.active_orders.discard(oid)
                    stats.delivered_count += 1

        try:
            await asyncio.wait_for(stop_event.wait(), timeout=5.0)
        except asyncio.TimeoutError:
            pass


async def drive_order(
    client: httpx.AsyncClient,
    customer: dict,
    restaurant: dict,
    webhook_secret: str,
    orders: Dict[str, OrderTrack],
    stats: Stats,
) -> None:
    pickup_lat = BASE_LAT + random.uniform(-0.015, 0.015)
    pickup_lng = BASE_LNG + random.uniform(-0.015, 0.015)
    dropoff_lat = pickup_lat + random.uniform(-0.015, 0.015)
    dropoff_lng = pickup_lng + random.uniform(-0.015, 0.015)

    idem_key = f"sim-{uuid.uuid4()}"
    order_payload = {
        "restaurantId": restaurant["id"],
        "items": [{"sku": "SKU-1", "name": "Margherita Pizza", "quantity": 1, "unitPrice": 249.00}],
        "pickup": {"lat": pickup_lat, "lng": pickup_lng},
        "dropoff": {"lat": dropoff_lat, "lng": dropoff_lng},
        "currency": "INR",
    }
    cust_headers = {"Authorization": f"Bearer {customer['token']}", "Idempotency-Key": idem_key}
    create_resp = await timed_request(client, stats, "POST", "/api/orders", json=order_payload, headers=cust_headers)
    if create_resp is None or create_resp.status_code not in (200, 201):
        stats.errors += 1
        return

    body = create_resp.json()
    order_id = body["id"]
    total = body["total"]
    stats.created_count += 1

    orders[order_id] = OrderTrack(
        id=order_id,
        restaurant_id=restaurant["id"],
        restaurant_token=restaurant["token"],
        pickup_lat=pickup_lat,
        pickup_lng=pickup_lng,
        dropoff_lat=dropoff_lat,
        dropoff_lng=dropoff_lng,
    )

    # Signed payment webhook
    webhook_body = json.dumps({
        "id": f"evt_{uuid.uuid4().hex}",
        "type": "payment.succeeded",
        "data": {"order_id": order_id, "amount": total},
    })
    sig = sign_webhook(webhook_secret, webhook_body)
    wh_resp = await timed_request(
        client,
        stats,
        "POST",
        "/api/payments/webhook",
        content=webhook_body,
        headers={"Content-Type": "application/json", "X-Signature": sig},
    )
    if wh_resp is None or wh_resp.status_code != 200:
        stats.errors += 1
        return

    # Restaurant transitions: PLACED -> ACCEPTED -> READY
    rest_headers = {"Authorization": f"Bearer {restaurant['token']}"}
    acc_resp = await timed_request(
        client, stats, "POST", f"/api/orders/{order_id}/status",
        json={"status": "ACCEPTED", "note": "kitchen accepted"},
        headers=rest_headers,
    )
    if acc_resp is None or acc_resp.status_code != 200:
        stats.errors += 1
        return

    ready_resp = await timed_request(
        client, stats, "POST", f"/api/orders/{order_id}/status",
        json={"status": "READY", "note": "order ready for dispatch"},
        headers=rest_headers,
    )
    if ready_resp is None or ready_resp.status_code != 200:
        stats.errors += 1


async def run_simulation(base_url: str, webhook_secret: str) -> int:
    stats = Stats()
    orders: Dict[str, OrderTrack] = {}
    total_orders = 300
    duration_seconds = 120.0
    interval = duration_seconds / total_orders

    limits = httpx.Limits(max_connections=150, max_keepalive_connections=100)
    timeout = httpx.Timeout(30.0)

    async with httpx.AsyncClient(base_url=base_url.rstrip("/"), limits=limits, timeout=timeout) as client:
        # Spawn 100 riders (capacity=2), 10 restaurants, 50 customers
        seed_resp = await client.post(
            "/api/eval/actors",
            json={
                "riders": 100,
                "restaurants": 10,
                "customers": 50,
                "near": {"lat": BASE_LAT, "lng": BASE_LNG},
                "rider_capacity": 2,
            },
        )
        if seed_resp.status_code not in (200, 201):
            print(f"ERROR: POST /api/eval/actors failed with HTTP {seed_resp.status_code}: {seed_resp.text}")
            return 1

        actors = seed_resp.json()
        riders = [
            RiderState(
                id=r["id"],
                token=r["token"],
                capacity=r["capacity"],
                lat=BASE_LAT + random.uniform(-0.01, 0.01),
                lng=BASE_LNG + random.uniform(-0.01, 0.01),
            )
            for r in actors["riders"]
        ]
        restaurants = actors["restaurants"]
        customers = actors["customers"]

        stop_event = asyncio.Event()
        rider_tasks = [
            asyncio.create_task(rider_loop(client, r, orders, stats, stop_event))
            for r in riders
        ]

        order_tasks: List[asyncio.Task] = []
        for i in range(total_orders):
            cust = customers[i % len(customers)]
            rest = restaurants[i % len(restaurants)]
            order_tasks.append(asyncio.create_task(drive_order(client, cust, rest, webhook_secret, orders, stats)))
            await asyncio.sleep(interval)

        await asyncio.gather(*order_tasks, return_exceptions=True)

        # Grace window for riders to finish dispatching & delivering remaining orders
        grace_deadline = time.monotonic() + 30.0
        while time.monotonic() < grace_deadline and stats.delivered_count < stats.created_count:
            await asyncio.sleep(1.0)

        stop_event.set()
        await asyncio.gather(*rider_tasks, return_exceptions=True)

    p50 = stats.percentile(50)
    p95 = stats.percentile(95)
    avg = statistics.mean(stats.latencies_ms) if stats.latencies_ms else 0.0

    print("\n=== Tomato Live Simulator Report ===")
    print(f"Base URL:             {base_url}")
    print(f"Total orders created: {stats.created_count} / {total_orders}")
    print(f"Delivered count:      {stats.delivered_count}")
    print(f"Double assignments:   {stats.double_assignments} (MUST be 0)")
    print(f"Capacity violations:  {stats.capacity_violations} (MUST be 0)")
    print(f"Latency avg/p50/p95:  {avg:.1f}ms / {p50:.1f}ms / {p95:.1f}ms")
    print(f"Error count:          {stats.errors}")
    print("====================================\n")

    return 0 if (stats.double_assignments == 0 and stats.capacity_violations == 0) else 2


def main() -> None:
    parser = argparse.ArgumentParser(description="Tomato Live G2 Load Simulator")
    parser.add_argument("--base-url", default="http://localhost:8080", help="Target server base URL")
    parser.add_argument("--webhook-secret", default="whsec_aiopen_r2_test", help="HMAC-SHA256 webhook secret")
    args = parser.parse_args()
    raise SystemExit(asyncio.run(run_simulation(args.base_url, args.webhook_secret)))


if __name__ == "__main__":
    main()
