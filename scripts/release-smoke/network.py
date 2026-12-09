"""The network smoke test's judging logic (#127), kept free of adb so it can be unit-tested.

network-smoke.py records three things during an offline run on the emulator:
  - the app UID's packet counters (an iptables owner match in OUTPUT, both families),
  - every connection the app UID opened (conntrack flows that carry its CONNMARK bit),
  - the emulator's packet capture, from which the DNS queries are read. DNS lookups leave from Android's
    resolver, not from the app's UID, so the counters can't see them; every query between the run's two
    marker lookups is judged instead.
This module turns those into a verdict.
"""
from __future__ import annotations

import ipaddress
import re
import struct
from dataclasses import dataclass, field

# What the AOSP image may look up by itself at any time, so also while the app runs: network validation
# (NetworkStack's http probe connectivitycheck.gstatic.com, its https probe and fallbacks www.google.com and
# play.googleapis.com), network time and remote key provisioning. The same list as
# marmalade-stt-android's network-smoke.py.
SYSTEM_NAMES = frozenset({"connectivitycheck.gstatic.com", "www.google.com", "play.googleapis.com",
                          "time.android.com", "remoteprovisioning.googleapis.com"})
# The marker names' zone: example.com is reserved for documentation, so a lookup only gets an NXDOMAIN.
MARKER_ZONE = "network-smoke.example.com"
# Bit 31 of the conntrack mark: Android uses the low 20 bits for its network and permission marks.
CONNMARK = 0x80000000
COUNTER_COMMENT = "smoke-count"


def marker_names(run_id: str) -> dict[str, str]:
    """The two lookups that bound the judged window on the capture's own clock."""
    return {k: f"{k}-{run_id}.{MARKER_ZONE}" for k in ("start", "end")}


# -- the app UID's counters and connections -------------------------------------------------------------------
def counter_packets(iptables_listing: str) -> int:
    """Packets counted by the run's owner-match rule in `iptables -L OUTPUT -v -x -n` output."""
    return sum(int(line.split()[0]) for line in iptables_listing.splitlines() if COUNTER_COMMENT in line)


def marked_flows(conntrack: str) -> set[tuple[str, str, str | None, str, str | None]]:
    """(protocol, src, sport, dst, dport) of every /proc/net/nf_conntrack line that carries CONNMARK."""
    flows = set()
    for line in conntrack.splitlines():
        m = re.search(r"\bmark=(\d+)", line)
        if not m or not int(m.group(1)) & CONNMARK:
            continue
        f = line.split()
        first: dict[str, str] = {}  # the first src/dst/ports of a line: the original direction
        for x in f:
            if "=" in x:
                k, v = x.split("=", 1)
                first.setdefault(k, v)
        src, dst = (str(ipaddress.ip_address(first[k])) for k in ("src", "dst"))
        flows.add((f[2], src, first.get("sport"), dst, first.get("dport")))
    return flows


# TCP states in /proc/net/tcp{,6} that hold no socket able to send: LISTEN, and TIME_WAIT (a kernel
# minisocket with no owner, so the owner match and CONNMARK never see its packets).
_QUIET_TCP_STATES = {"0A", "06"}
_TCP_STATE_NAMES = {"01": "ESTABLISHED", "02": "SYN_SENT", "03": "SYN_RECV", "04": "FIN_WAIT1",
                    "05": "FIN_WAIT2", "07": "CLOSE", "08": "CLOSE_WAIT", "09": "LAST_ACK", "0B": "CLOSING"}


def _proc_net_address(hex_addr: str) -> str:
    """`0472528C:01BB` (an address in host order per 32-bit word, little-endian here) as `140.82.114.4:443`."""
    addr, port = hex_addr.split(":")
    raw = b"".join(bytes.fromhex(addr[i:i + 8])[::-1] for i in range(0, len(addr), 8))
    ip = ipaddress.ip_address(raw)
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped:
        ip = ip.ipv4_mapped
    return f"{ip}:{int(port, 16)}"


def open_tcp_sockets(proc_net_tcp: str, uid: str) -> list[str]:
    """The [uid]'s TCP sockets in `/proc/net/tcp` and `/proc/net/tcp6` text that could still send a packet
    (any state but LISTEN and TIME_WAIT), as `remote STATE`. A download leaves pooled keep-alive
    connections behind: when the server closes one, the phone's ACK, and the app's FIN when its pool
    evicts the connection (Android's HttpURLConnection keeps idle ones 5 min), count as the app's packets.
    So the judged window opens only once this is empty."""
    out = []
    for line in proc_net_tcp.splitlines():
        f = line.split()
        if len(f) < 8 or not f[0].endswith(":") or f[7] != uid or f[3] in _QUIET_TCP_STATES:
            continue
        out.append(f"{_proc_net_address(f[2])} {_TCP_STATE_NAMES.get(f[3], f[3])}")
    return out


def in_app_plays(logcat: str) -> int:
    """In-app plays started: each holds a TTS session to the app's own engine (TopAppHold, #52)."""
    return sum("self session bound" in line for line in logcat.splitlines())


# -- DNS queries from the packet capture -----------------------------------------------------------------------
def dns_queries(pcap: bytes) -> list[tuple[float, str]]:
    """(capture time, name) of every DNS query (UDP to port 53) in a pcap with Ethernet framing."""
    queries: list[tuple[float, str]] = []
    if len(pcap) < 24:
        return queries
    end = "<" if struct.unpack("<I", pcap[:4])[0] in (0xA1B2C3D4, 0xA1B23C4D) else ">"
    if struct.unpack(end + "I", pcap[20:24])[0] != 1:
        raise ValueError("not an Ethernet capture")
    pos = 24
    while pos + 16 <= len(pcap):
        sec, usec, incl = struct.unpack(end + "III", pcap[pos:pos + 12])
        frame = pcap[pos + 16:pos + 16 + incl]
        pos += 16 + incl
        if len(frame) < 14:
            continue
        ethertype, p = struct.unpack(">H", frame[12:14])[0], frame[14:]
        if ethertype == 0x0800 and len(p) >= 20:
            proto, l4 = p[9], p[(p[0] & 15) * 4:]
        elif ethertype == 0x86DD and len(p) >= 40:
            proto, l4 = p[6], p[40:]
        else:
            continue
        if proto == 17 and len(l4) >= 8 and struct.unpack(">H", l4[2:4])[0] == 53:
            name = dns_question(l4[8:])
            if name:
                queries.append((sec + usec / 1e6, name))
    return queries


def dns_question(b: bytes) -> str | None:
    """The first question's name of a DNS query; None for a response or a truncated packet."""
    labels, p = [], 12
    try:
        if struct.unpack(">H", b[2:4])[0] & 0x8000:
            return None
        while b[p]:
            labels.append(b[p + 1:p + 1 + b[p]].decode("ascii", "replace"))
            p += 1 + b[p]
    except (IndexError, struct.error):
        return None
    return ".".join(labels).lower()


@dataclass
class DnsVerdict:
    ok: bool
    lines: list[str] = field(default_factory=list)


def judge_dns(queries: list[tuple[float, str]], markers: dict[str, str]) -> DnsVerdict:
    """Every lookup between the start and end markers must be one of Android's own (SYSTEM_NAMES).

    Every lookup in the window counts, also of a name the image looked up before it. A repeat Android answers
    from its cache never reaches the capture, and sends nothing either. If either marker is missing, the
    capture saw no DNS at all and nothing can be judged: a FAIL."""
    at = {k: min((t for t, n in queries if n == m), default=None) for k, m in markers.items()}
    if None in at.values():
        missing = ", ".join(markers[k] for k, t in at.items() if t is None)
        return DnsVerdict(False, [f"DNS: the capture holds no lookup of {missing}, so it saw no DNS: FAIL"])
    if at["end"] < at["start"]:
        return DnsVerdict(False, ["DNS: the end marker comes before the start marker: FAIL"])
    judged = sorted({n for t, n in queries if at["start"] <= t <= at["end"] and not n.endswith(MARKER_ZONE)})
    system = [n for n in judged if n in SYSTEM_NAMES]
    others = [n for n in judged if n not in SYSTEM_NAMES]
    ok = not others
    return DnsVerdict(ok, [
        f"DNS lookups in the window ({at['end'] - at['start']:.0f} s): Android's own: {', '.join(system) or 'none'}; "
        f"others: {', '.join(others) or 'none'}: {'PASS' if ok else 'FAIL'}"])


# -- the verdict -----------------------------------------------------------------------------------------------
@dataclass
class Run:
    """What one run recorded."""
    packets: int                      # the app UID's packets during the offline run
    flows: set                        # the app UID's connections during the offline run
    queries: list[tuple[float, str]]  # every DNS query in the capture
    markers: dict[str, str]
    spoke: list[str]                  # per in-app play and probe voice: "ok" or why not
    control_packets: int              # after the window: the counter once the control packet went out
    control_flows: set                # ... and the connections seen then


def judge(run: Run) -> tuple[bool, list[str]]:
    lines = []
    spoke_ok = bool(run.spoke) and all(s == "ok" for s in run.spoke)
    how = "all spoke" if spoke_ok else "not all spoke: " + "; ".join(run.spoke) if run.spoke else "none ran"
    lines.append(f"Speaking: {len(run.spoke)} play(s) and probe request(s), {how}: {'PASS' if spoke_ok else 'FAIL'}")
    net_ok = run.packets == 0 and not run.flows
    lines.append(f"App UID during the offline run: {run.packets} packet(s), {len(run.flows)} connection(s): "
                 f"{'PASS' if net_ok else 'FAIL'}")
    lines += [f"  connection: {p} {dst}" + (f":{dport}" if dport else "") for p, _, _, dst, dport in sorted(run.flows, key=str)]
    dns = judge_dns(run.queries, run.markers)
    lines += dns.lines
    # The positive control: one packet sent as the app's UID after the window. Without it, a counter or a
    # mark that never matched would read as a clean run.
    control_ok = run.control_packets > run.packets and len(run.control_flows) > len(run.flows)
    lines.append(f"Positive control (one packet as the app's UID): counter {run.packets} -> {run.control_packets}, "
                 f"connections {len(run.flows)} -> {len(run.control_flows)}: {'PASS' if control_ok else 'FAIL'}")
    ok = spoke_ok and net_ok and dns.ok and control_ok
    lines.append("NETWORK SMOKE " + ("PASS" if ok else "FAIL"))
    return ok, lines
