"""The voice roster's cache logic (#225): a rerun with nothing changed renders nothing; any input change
renders only the pairs it touches.  python3 -m unittest discover scripts/voice-roster"""
import json
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import cache  # noqa: E402
import plan as P  # noqa: E402

LATENT_VOICE = {"key": "mary", "latent": {"sha256": "a" * 64}, "clip": {"path": "x", "sha256": "b" * 64}}
CLIP_VOICE = {"key": "jenny", "latent": None, "clip": {"path": "y", "sha256": "c" * 64}}
ENGINES = [{"id": "en", "lang": "en", "sha256": "e1"}, {"id": "ja", "lang": "ja", "sha256": "e2"}]
SENTENCES = {"en": [{"id": "s1", "model": "Hello there."}, {"id": "s2", "model": "Good night."}],
             "ja": [{"id": "s1", "model": "こんにちは."}]}


def jobs(voices=(LATENT_VOICE, CLIP_VOICE), engines=ENGINES, sentences=SENTENCES, enc="enc1"):
    vs = [dict(v, renderable=True) for v in voices]
    return P.build_jobs(vs, engines, sentences, enc)


def fake_render(root, key, wav=True, meta=True):
    d = Path(root) / "renders"
    d.mkdir(parents=True, exist_ok=True)
    if wav:
        (d / f"{key}.wav").write_bytes(b"RIFF")
    if meta:
        (d / f"{key}.json").write_text("{}")


class KeyTest(unittest.TestCase):
    def test_same_inputs_same_key(self):
        self.assertEqual([j["key"] for j in jobs()], [j["key"] for j in jobs()])

    def test_keys_are_unique_per_pair_and_sentence(self):
        ks = [j["key"] for j in jobs()]
        self.assertEqual(len(ks), 2 * (2 + 1))
        self.assertEqual(len(set(ks)), len(ks))

    def test_each_input_changes_the_key(self):
        ident = cache.voice_identity(LATENT_VOICE)
        base = cache.render_key(ident, "e1", "Hello.", 1, 0.3)
        self.assertNotEqual(base, cache.render_key({"latent": "z" * 64}, "e1", "Hello.", 1, 0.3))
        self.assertNotEqual(base, cache.render_key(ident, "e9", "Hello.", 1, 0.3))
        self.assertNotEqual(base, cache.render_key(ident, "e1", "Hello!", 1, 0.3))
        self.assertNotEqual(base, cache.render_key(ident, "e1", "Hello.", 2, 0.3))
        self.assertNotEqual(base, cache.render_key(ident, "e1", "Hello.", 1, 0.7))
        self.assertNotEqual(base, cache.render_key(ident, "e1", "Hello.", 1, 0.3, renderer="999"))

    def test_a_voice_renders_at_its_locked_temperature(self):
        # #284: a lock above the default is a new take; a 0.3 lock is the same take as no lock, so it re-renders nothing.
        base = jobs(voices=(LATENT_VOICE,))
        self.assertEqual({j["temperature"] for j in base}, {P.TEMPERATURE})
        self.assertEqual([j["key"] for j in jobs(voices=(dict(LATENT_VOICE, temperature=0.3),))], [j["key"] for j in base])
        lively = jobs(voices=(dict(LATENT_VOICE, temperature=1.0),))
        self.assertEqual({j["temperature"] for j in lively}, {1.0})
        self.assertFalse({j["key"] for j in lively} & {j["key"] for j in base})

    def test_latent_voice_ignores_its_clip_and_the_encoder(self):
        a = cache.voice_identity(LATENT_VOICE, "enc1")
        b = cache.voice_identity(dict(LATENT_VOICE, clip={"path": "z", "sha256": "d" * 64}), "enc2")
        self.assertEqual(a, b)

    def test_clip_voice_depends_on_clip_and_encoder(self):
        a = cache.voice_identity(CLIP_VOICE, "enc1")
        self.assertNotEqual(a, cache.voice_identity(CLIP_VOICE, "enc2"))
        self.assertNotEqual(a, cache.voice_identity(dict(CLIP_VOICE, clip={"path": "y", "sha256": "d" * 64}), "enc1"))
        self.assertEqual(a["resampler"], cache.CLIP_RESAMPLER, "a clip resampled another way is another voice (#229)")
        with self.assertRaises(ValueError):
            cache.voice_identity(CLIP_VOICE)
        with self.assertRaises(ValueError):
            cache.voice_identity({"key": "rasa", "latent": None, "clip": None}, "enc1")

    def test_key_ignores_dict_order(self):
        self.assertEqual(cache.digest({"a": 1, "b": 2}), cache.digest({"b": 2, "a": 1}))


class RerunTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_rerun_with_no_changes_renders_nothing(self):
        js = jobs()
        self.assertEqual(len(cache.missing_renders(js, self.root)), len(js))
        for j in js:
            fake_render(self.root, j["key"])
        self.assertEqual(cache.missing_renders(jobs(), self.root), [])

    def test_a_new_voice_renders_only_its_pairs(self):
        for j in jobs():
            fake_render(self.root, j["key"])
        new = {"key": "rita", "latent": {"sha256": "f" * 64}, "clip": None}
        todo = cache.missing_renders(jobs(voices=(LATENT_VOICE, CLIP_VOICE, new)), self.root)
        self.assertEqual({j["voice"] for j in todo}, {"rita"})
        self.assertEqual(len(todo), 3)

    def test_a_changed_engine_renders_only_its_pairs(self):
        for j in jobs():
            fake_render(self.root, j["key"])
        engines = [ENGINES[0], dict(ENGINES[1], sha256="e2-new")]
        todo = cache.missing_renders(jobs(engines=engines), self.root)
        self.assertEqual({j["engine"] for j in todo}, {"ja"})
        self.assertEqual(len(todo), 2)

    def test_a_changed_sentence_renders_only_that_sentence(self):
        for j in jobs():
            fake_render(self.root, j["key"])
        s = json.loads(json.dumps(SENTENCES))
        s["en"][1]["model"] = "Good night, Sam."
        todo = cache.missing_renders(jobs(sentences=s), self.root)
        self.assertEqual({(j["engine"], j["sentence"]) for j in todo}, {("en", "s2")})

    def test_a_new_encoder_rerenders_only_clip_voices(self):
        for j in jobs():
            fake_render(self.root, j["key"])
        todo = cache.missing_renders(jobs(enc="enc2"), self.root)
        self.assertEqual({j["voice"] for j in todo}, {"jenny"})

    def test_a_half_written_render_is_not_done(self):
        js = jobs()
        fake_render(self.root, js[0]["key"], meta=False)
        fake_render(self.root, js[1]["key"], wav=False)
        todo = {j["key"] for j in cache.missing_renders(js, self.root)}
        self.assertIn(js[0]["key"], todo)
        self.assertIn(js[1]["key"], todo)

    def test_missing_scores(self):
        d = self.root / "scores" / "ecapa"
        d.mkdir(parents=True)
        (d / "k1.json").write_text("{}")
        self.assertEqual(cache.missing_scores(["k1", "k2", "k2"], self.root, "ecapa"), ["k2"])
        self.assertEqual(cache.missing_scores(["k1"], self.root, "wavlm"), ["k1"])

    def test_write_atomic_leaves_no_part_file(self):
        p = self.root / "a" / "b.json"
        cache.write_atomic(p, "{}")
        cache.write_atomic(p, b"[]")
        self.assertEqual(p.read_bytes(), b"[]")
        self.assertEqual([x.name for x in p.parent.iterdir()], ["b.json"])


if __name__ == "__main__":
    unittest.main()
