"""Tests for network.py, the network smoke test's judging logic (#127)."""
import struct
import unittest
from pathlib import Path

import network

FIXTURES = Path(__file__).resolve().parent / "fixtures" / "network"
MARKERS = network.marker_names("1762230000-4242")


def dns_query(name: str, response: bool = False) -> bytes:
    flags = 0x8180 if response else 0x0100
    qname = b"".join(bytes([len(p)]) + p.encode() for p in name.split(".")) + b"\0"
    return struct.pack(">HHHHHH", 0x1234, flags, 1, 0, 0, 0) + qname + struct.pack(">HH", 1, 1)


def frame(payload: bytes, dport: int = 53, sport: int = 40000, ipv6: bool = False) -> bytes:
    udp = struct.pack(">HHHH", sport, dport, 8 + len(payload), 0) + payload
    if ipv6:
        ip = struct.pack(">IHBB", 6 << 28, len(udp), 17, 64) + bytes(16) + bytes(15) + b"\1"
        return bytes(12) + b"\x86\xdd" + ip + udp
    ip = struct.pack(">BBHHHBBH4s4s", 0x45, 0, 20 + len(udp), 0, 0, 64, 17, 0, bytes([10, 0, 2, 15]), bytes([10, 0, 2, 3]))
    return bytes(12) + b"\x08\x00" + ip + udp


def pcap(packets: list[tuple[float, bytes]]) -> bytes:
    out = struct.pack("<IHHiIII", 0xA1B2C3D4, 2, 4, 0, 0, 65535, 1)
    for t, f in packets:
        out += struct.pack("<IIII", int(t), int(round((t % 1) * 1e6)), len(f), len(f)) + f
    return out


def clean_run_capture(extra: list[tuple[float, str]] = ()) -> bytes:
    """A run's DNS as the emulator records it: the image's own lookups around the two markers."""
    queries = [(100.0, "connectivitycheck.gstatic.com"), (101.0, "g.co"), (110.0, MARKERS["start"]),
               (150.0, "www.google.com"), (190.0, "time.android.com"), (200.0, MARKERS["end"]),
               (230.0, "g.co"), *extra]
    return pcap([(t, frame(dns_query(n))) for t, n in sorted(queries)])


def run(**kw) -> network.Run:
    base = dict(packets=0, flows=set(), queries=network.dns_queries(clean_run_capture()), markers=MARKERS,
                spoke=["ok"] * 8, control_packets=1,
                control_flows={("udp", "10.0.2.15", "41000", "10.0.2.2", "9")})
    base.update(kw)
    return network.Run(**base)


class DnsTest(unittest.TestCase):
    def test_queries_are_read_from_ipv4_and_ipv6_frames(self):
        cap = pcap([(1.5, frame(dns_query("a.example.org"))), (2.0, frame(dns_query("b.example.org"), ipv6=True))])
        self.assertEqual([(1.5, "a.example.org"), (2.0, "b.example.org")], network.dns_queries(cap))

    def test_responses_and_other_ports_are_not_queries(self):
        cap = pcap([(1.0, frame(dns_query("a.example.org", response=True), dport=40000, sport=53)),
                    (2.0, frame(dns_query("b.example.org"), dport=5353))])
        self.assertEqual([], network.dns_queries(cap))

    def test_a_truncated_packet_is_skipped(self):
        self.assertEqual([], network.dns_queries(pcap([(1.0, frame(dns_query("a.example.org"))[:50])])))

    def test_clean_window_passes(self):
        v = network.judge_dns(network.dns_queries(clean_run_capture()), MARKERS)
        self.assertTrue(v.ok, v.lines)
        # g.co is looked up before and after the window, never judged.
        self.assertNotIn("g.co", v.lines[0])

    def test_a_lookup_in_the_window_fails(self):
        cap = clean_run_capture([(160.0, "mobile.events.data.microsoft.com")])
        v = network.judge_dns(network.dns_queries(cap), MARKERS)
        self.assertFalse(v.ok)
        self.assertIn("others: mobile.events.data.microsoft.com: FAIL", v.lines[0])

    def test_a_repeat_of_a_name_seen_before_the_window_still_counts(self):
        v = network.judge_dns(network.dns_queries(clean_run_capture([(170.0, "g.co")])), MARKERS)
        self.assertFalse(v.ok)

    def test_a_reversed_window_fails(self):
        swapped = {"start": MARKERS["end"], "end": MARKERS["start"]}
        self.assertFalse(network.judge_dns(network.dns_queries(clean_run_capture()), swapped).ok)

    def test_no_markers_means_no_dns_was_seen(self):
        v = network.judge_dns([(1.0, "www.google.com")], MARKERS)
        self.assertFalse(v.ok)
        self.assertIn("saw no DNS", v.lines[0])


class RecordedTest(unittest.TestCase):
    """Output recorded from the emulator (android-35 default image) on 2026-11-03."""

    def test_counter(self):
        listing = (FIXTURES / "iptables-output.txt").read_text()
        self.assertEqual(2, network.counter_packets(listing))
        self.assertEqual(0, network.counter_packets(listing.replace("       2      120 ", "       0        0 ")))

    def test_marked_flows(self):
        flows = network.marked_flows((FIXTURES / "nf_conntrack.txt").read_text())
        # Android's own marks (low bits only) are not the app's; the CONNMARK bit is.
        self.assertEqual({("tcp", "10.0.2.15", "45156", "10.0.2.2", "22")}, flows)

    def test_in_app_plays(self):
        logcat = (FIXTURES / "topapphold-logcat.txt").read_text()
        self.assertEqual(2, network.in_app_plays(logcat))
        self.assertEqual(0, network.in_app_plays(""))

    def test_recorded_clean_capture(self):
        cap = FIXTURES / "clean-dns.pcap"
        markers = dict(line.split("=", 1) for line in (FIXTURES / "clean-markers.txt").read_text().split())
        v = network.judge_dns(network.dns_queries(cap.read_bytes()), markers)
        self.assertTrue(v.ok, v.lines)


class OpenSocketsTest(unittest.TestCase):
    """The window waits until the app's UID holds no TCP socket that could still send (#380: the download's
    pooled github.com connection, closed by GitHub 30 s idle, sent the phone's ACK inside the window)."""
    HEADER = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode"
    # 10.0.2.15:40486 -> 140.82.114.4:443, owned by uid 10148, in the given state.
    V4 = "   0: 0F02000A:9E26 0472528C:01BB {st} 00000000:00000000 00:00000000 00000000 {uid}        0 4242 1"
    # [::ffff:10.0.2.15]:41000 -> [::ffff:185.199.111.133]:443 (an IPv4 peer on an IPv6 socket).
    V6 = ("   0: 0000000000000000FFFF00000F02000A:A028 0000000000000000FFFF0000856FC7B9:01BB {st} "
          "00000000:00000000 00:00000000 00000000 {uid}        0 4343 1")

    def sockets(self, *lines: str) -> list[str]:
        return network.open_tcp_sockets("\n".join([self.HEADER, *lines]), "10148")

    def test_an_open_connection_is_named_with_its_remote_and_state(self):
        self.assertEqual(self.sockets(self.V4.format(st="01", uid=10148)), ["140.82.114.4:443 ESTABLISHED"])

    def test_close_wait_still_counts(self):
        # The server closed it; the app's FIN comes when its pool evicts the connection.
        self.assertEqual(self.sockets(self.V4.format(st="08", uid=10148)), ["140.82.114.4:443 CLOSE_WAIT"])

    def test_ipv4_mapped_peers_on_tcp6_are_read(self):
        self.assertEqual(self.sockets(self.V6.format(st="01", uid=10148)), ["185.199.111.133:443 ESTABLISHED"])

    def test_listen_time_wait_and_other_uids_are_quiet(self):
        self.assertEqual(self.sockets(self.V4.format(st="0A", uid=10148), self.V4.format(st="06", uid=0),
                                      self.V4.format(st="06", uid=10148), self.V6.format(st="01", uid=10149)), [])

    def test_no_sockets(self):
        self.assertEqual(self.sockets(), [])


class JudgeTest(unittest.TestCase):
    def test_clean_run_passes(self):
        ok, lines = network.judge(run())
        self.assertTrue(ok, lines)
        self.assertEqual("NETWORK SMOKE PASS", lines[-1])

    def test_a_packet_fails(self):
        self.assertFalse(network.judge(run(packets=3, control_packets=4))[0])

    def test_a_connection_fails(self):
        flow = ("tcp", "10.0.2.15", "50000", "10.0.2.2", "443")
        ok, lines = network.judge(run(flows={flow}, control_flows={flow, ("udp", "10.0.2.15", "1", "10.0.2.2", "9")}))
        self.assertFalse(ok)
        self.assertIn("  connection: tcp 10.0.2.2:443", lines)

    def test_a_lookup_fails(self):
        cap = clean_run_capture([(160.0, "sentry.io")])
        self.assertFalse(network.judge(run(queries=network.dns_queries(cap)))[0])

    def test_a_dead_counter_fails(self):
        # The control packet went out, yet nothing counted it: the clean numbers prove nothing.
        ok, lines = network.judge(run(control_packets=0))
        self.assertFalse(ok)
        self.assertTrue(any(l.startswith("Positive control") and l.endswith("FAIL") for l in lines))

    def test_unmarked_connections_fail_the_control(self):
        self.assertFalse(network.judge(run(control_flows=set()))[0])

    def test_silence_fails(self):
        self.assertFalse(network.judge(run(spoke=["ok", "kitten-direct-v0_8:Leo: no audio"]))[0])
        self.assertFalse(network.judge(run(spoke=[]))[0])


if __name__ == "__main__":
    unittest.main()
