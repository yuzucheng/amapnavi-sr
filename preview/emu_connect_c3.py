#!/usr/bin/env python3
"""Connect Android Emulator AmapNavi to LAN C3 (192.168.11.221) by forwarding UDP 7705."""
import json
import socket
import sys

C3_IP = sys.argv[1] if len(sys.argv) > 1 else "192.168.11.221"
sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
payload = json.dumps({
    "ip": C3_IP,
    "port": 7706,
    "IsOnroad": True,
    "active": True,
    "v_ego_kph": 68,
    "v_cruise_kph": 80,
}).encode("utf-8")
sock.sendto(payload, ("127.0.0.1", 7705))
print(f"Sent C3 discovery packet ({C3_IP}:7706) -> emulator UDP 7705")
