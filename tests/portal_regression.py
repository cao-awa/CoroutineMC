#!/usr/bin/env python3
"""Exercise real mob portal travel on an isolated, headless Fabric server.

Requires Java 25, Gradle, and Python 3. Run from any directory:
    python3 tests/portal_regression.py --accept-eula
The disposable server world and logs live under build/portal-regression.
"""

import argparse
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import struct
import subprocess
import time


ROOT = Path(__file__).resolve().parents[1]
RUN = ROOT / "build" / "portal-regression"


class Rcon:
    def __init__(self, port, password):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=30)
        self.request = 0
        self.exchange(3, password)

    def receive(self, length):
        data = b""
        while len(data) < length:
            part = self.sock.recv(length - len(data))
            if not part:
                raise EOFError("Server closed the RCON connection")
            data += part
        return data

    def exchange(self, kind, payload):
        self.request += 1
        body = struct.pack("<ii", self.request, kind) + payload.encode() + b"\0\0"
        self.sock.sendall(struct.pack("<i", len(body)) + body)
        length, = struct.unpack("<i", self.receive(4))
        response = self.receive(length)
        request, _ = struct.unpack("<ii", response[:8])
        if request != self.request:
            raise RuntimeError("Unexpected RCON request ID (or authentication failed)")
        return response[8:-2].decode("utf-8", errors="replace")

    def command(self, command):
        result = self.exchange(2, command)
        print(f"> {command}\n{result}", flush=True)
        return result


def await_condition(predicate, description, timeout=60):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return
        time.sleep(0.1)
    raise AssertionError(f"Timed out: {description}")


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def portal(rcon, dimension, x):
    prefix = f"execute in minecraft:{dimension} run "
    rcon.command(prefix + f"fill {x - 2} 78 -2 {x + 5} 86 2 minecraft:air")
    rcon.command(prefix + f"fill {x - 2} 79 -2 {x + 5} 79 2 minecraft:obsidian")
    rcon.command(prefix + f"fill {x} 79 0 {x + 3} 83 0 minecraft:obsidian")
    rcon.command(prefix + f"fill {x + 1} 80 0 {x + 2} 82 0 minecraft:nether_portal[axis=x]")


def summon(rcon, dimension, x, tag, entity="pig"):
    result = rcon.command(
        f'execute in minecraft:{dimension} run summon minecraft:{entity} {x} 80 0.5 '
        f'{{Tags:["{tag}"],NoAI:1b,NoGravity:1b,Invulnerable:1b,PersistenceRequired:1b}}'
    )
    assert "Summoned new" in result, f"Failed to summon {tag}: {result}"


def arrived(rcon, dimension, tag):
    # Without a positional filter @e also searches other dimensions.
    result = rcon.exchange(2, f'execute in minecraft:{dimension} if entity @e[tag={tag},distance=0..]')
    return "Test passed" in result


def exercise(rcon):
    rcon.command("tick freeze")
    status = rcon.command("coroutinemc")
    for expected in ("enabled=true", "groups=4", "chunk-atomic", "entities=true"):
        assert expected in status, f"Missing scheduler precondition: {expected}"
    for dimension in ("overworld", "the_nether"):
        rcon.command(f"execute in minecraft:{dimension} run forceload add -64 -64 96 64")
        # A second occupied chunk is essential: runGrouped stays serial for one group.
        summon(rcon, dimension, 48.5, f"sentinel_{dimension}")
    portal(rcon, "overworld", 0)
    portal(rcon, "the_nether", 8)
    # The two worlds deliberately differ at each destination portal coordinate.
    rcon.command("execute in minecraft:overworld run fill 9 80 0 10 82 0 minecraft:air")
    rcon.command("execute in minecraft:the_nether run fill 1 80 0 2 82 0 minecraft:grass_block")
    rcon.command("tick unfreeze")
    summon(rcon, "overworld", 1.5, "outbound")
    await_condition(lambda: arrived(rcon, "the_nether", "outbound"), "pig reaches the Nether")
    print("PASS overworld -> Nether: existing portal, overlapping chunk coordinates", flush=True)
    rcon.command("execute in minecraft:the_nether run data get entity @e[tag=outbound,distance=0..,limit=1] Pos")
    rcon.command("execute in minecraft:the_nether run kill @e[tag=outbound]")
    summon(rcon, "the_nether", 9.5, "inbound")
    await_condition(lambda: arrived(rcon, "overworld", "inbound"), "pig reaches the Overworld")
    print("PASS Nether -> overworld: existing portal, grass block at source-world coordinates", flush=True)
    rcon.command("execute in minecraft:overworld run data get entity @e[tag=inbound,distance=0..,limit=1] Pos")
    rcon.command("execute in minecraft:overworld run kill @e[tag=inbound]")

    # Remove the destination gate so the first mob must create a complete one.
    rcon.command("execute in minecraft:the_nether run fill 8 79 0 11 83 0 minecraft:air")
    summon(rcon, "overworld", 1.5, "created")
    await_condition(lambda: arrived(rcon, "the_nether", "created"), "new exit portal is created")
    result = rcon.command(
        "execute in minecraft:the_nether as @e[tag=created,distance=0..,limit=1] at @s "
        "if block ~ ~ ~ minecraft:nether_portal"
    )
    assert "Test passed" in result, "Mob must arrive inside an intact portal"
    print("PASS overworld -> Nether: newly created exit portal", flush=True)
    rcon.command("execute in minecraft:the_nether run kill @e[tag=created]")

    for index in range(12):
        summon(rcon, "overworld", 1.5, f"batch_{index}", "pig" if index % 2 == 0 else "cow")
    await_condition(
        lambda: all(arrived(rcon, "the_nether", f"batch_{index}") for index in range(12)),
        "all 12 pigs/cows arrive",
    )
    print("PASS repeated travel: all 12 pigs/cows arrived", flush=True)

    rcon.command("coroutinemc enabled false")
    summon(rcon, "overworld", 1.5, "serial")
    await_condition(lambda: arrived(rcon, "the_nether", "serial"), "serial control reaches Nether")
    print("PASS serial control with CoroutineMC disabled", flush=True)
    rcon.command("coroutinemc enabled true")
    rcon.command("coroutinemc")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--accept-eula", action="store_true", help="Accept https://aka.ms/MinecraftEULA for this test server")
    parser.add_argument("--gradle", default="gradle")
    args = parser.parse_args()
    if not args.accept_eula:
        parser.error("--accept-eula is required to start the disposable Minecraft server")
    if RUN.exists():
        shutil.rmtree(RUN)
    (RUN / "config").mkdir(parents=True)
    password = secrets.token_hex(16)
    port = free_port()
    (RUN / "eula.txt").write_text("eula=true\n")
    (RUN / "server.properties").write_text(
        "server-ip=127.0.0.1\nonline-mode=false\nenable-rcon=true\n"
        f"server-port={free_port()}\nrcon.port={port}\nrcon.password={password}\n"
        "broadcast-rcon-to-ops=false\npause-when-empty-seconds=-1\n"
        "view-distance=5\nsimulation-distance=5\nmax-tick-time=60000\n"
        "level-seed=5\nlevel-type=minecraft:flat\ngenerate-structures=false\n"
        'generator-settings={"biome":"minecraft:plains","layers":['
        '{"block":"minecraft:bedrock","height":1},'
        '{"block":"minecraft:dirt","height":2},'
        '{"block":"minecraft:grass_block","height":1}]}\n'
    )
    config = json.loads((ROOT / "src/main/resources/assets/coroutinemc/default_config.json").read_text())
    config["group_count"] = 4
    (RUN / "config/coroutinemc.json").write_text(json.dumps(config))
    print(f"RUN {time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())} {ROOT}", flush=True)
    command = [args.gradle, "runPortalRegression", "--console=plain"]
    print(f"SERVER {' '.join(command)} (nogui, loopback only)", flush=True)
    with (RUN / "console.log").open("w") as output:
        process = subprocess.Popen(command, cwd=ROOT, stdout=output, stderr=subprocess.STDOUT, start_new_session=True)
        rcon = None
        try:
            def ready():
                if process.poll() is not None:
                    raise RuntimeError(f"Server exited {process.returncode}; see {RUN / 'console.log'}")
                log = (RUN / "console.log").read_text()
                return "RCON running" in log and all(
                    f"parallel tick groups engaged for ResourceKey[minecraft:dimension / minecraft:{dimension}]" in log
                    for dimension in ("overworld", "the_nether")
                )

            await_condition(ready, "server startup and 200-tick settle window", timeout=300)
            rcon = Rcon(port, password)
            exercise(rcon)
            rcon.command("stop")
            process.wait(timeout=60)
            assert process.returncode == 0, f"Server exit: {process.returncode}"
            log = (RUN / "console.log").read_text()
            assert "Encountered an unexpected exception" not in log
            assert not list((RUN / "crash-reports").glob("*.txt"))
            print("PASS headless portal regression; clean server shutdown", flush=True)
        finally:
            if process.poll() is None:
                if rcon:
                    try:
                        rcon.exchange(2, "stop")
                    except (OSError, EOFError):
                        pass  # A crashing server may already have closed RCON.
                try:
                    process.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, 15)
                    process.wait(timeout=30)
            if rcon:
                rcon.sock.close()


if __name__ == "__main__":
    main()
