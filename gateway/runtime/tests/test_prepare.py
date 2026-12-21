"""Validate public Termux downloads with a synthetic archive and no network."""

import hashlib
import io
import json
import sys
import tarfile
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import patch
from urllib.error import HTTPError, URLError

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import prepare


PACKAGE = "pool/main/libt/libtalloc/libtalloc_2.5.0_x86_64.deb"
PRIMARY = "https://packages.termux.dev/apt/termux-main/"
MIRROR = "https://repository.su/termux/termux-main/"
SECONDARY = "https://termux.librehat.com/apt/termux-main/"


def response(data, url):
    stream = io.BytesIO(data)
    stream.url = url
    return stream


def missing(code=404):
    return HTTPError(PRIMARY + PACKAGE, code, "unavailable", {}, io.BytesIO())


def sample_deb():
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode="w:gz") as tar:
        for name in ("libandroid-shmem.so", "libtalloc.so.2.5.0", "proot", "loader"):
            item = tarfile.TarInfo("usr/lib/" + name)
            item.size = len(name)
            tar.addfile(item, io.BytesIO(name.encode()))
    archive = data.getvalue()
    header = f"{'data.tar.gz/':<16}{0:<12}{0:<6}{0:<6}{100644:<8}{len(archive):<10}`\n"
    return b"!<arch>\n" + header.encode() + archive


class TermuxDownloadTest(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.file = self.root / Path(PACKAGE).name
        self.deb = sample_deb()
        self.sources = {"deb": {PACKAGE: hashlib.sha256(self.deb).hexdigest()}}
        boundary = patch("urllib.request.urlopen")
        self.network = boundary.start()
        self.addCleanup(boundary.stop)

    def install(self, *answers):
        self.network.side_effect = answers
        with TemporaryDirectory(dir=self.root) as work:
            prepare.deb_files(Path(work), self.root, self.sources)
            self.assertEqual((Path(work) / "lib/libtalloc.so").read_bytes(), b"libtalloc.so.2.5.0")

    def urls(self):
        return [call.args[0].full_url for call in self.network.call_args_list]

    def test_missing_primary_uses_same_locked_path_and_cache(self):
        self.install(missing(), response(self.deb, MIRROR + PACKAGE))
        self.assertEqual(self.urls(), [PRIMARY + PACKAGE, MIRROR + PACKAGE])
        self.assertEqual(self.file.read_bytes(), self.deb)
        self.network.reset_mock()
        self.install()
        self.network.assert_not_called()

    def test_only_missing_packages_advance_to_another_mirror(self):
        self.install(missing(410), missing(), response(self.deb, SECONDARY + PACKAGE))
        self.assertEqual(self.urls(), [base + PACKAGE for base in (PRIMARY, MIRROR, SECONDARY)])

    def test_last_absence_and_other_failures_propagate(self):
        for errors in ((missing(), missing(410), missing()), (missing(403),),
                       (missing(), missing(503)), (URLError("unreachable"),)):
            with self.subTest(errors=errors):
                self.network.reset_mock()
                with self.assertRaises(URLError) as result:
                    self.install(*errors)
                self.assertIs(result.exception, errors[-1])
                if isinstance(result.exception, HTTPError):
                    result.exception.close()
                self.assertEqual(len(self.urls()), len(errors))
                self.assertFalse(self.file.exists())

    def test_mirror_cannot_replace_a_pin_or_weaken_transport_and_size_checks(self):
        for answer, reason in (
            (response(b"changed bytes", MIRROR + PACKAGE), "digest mismatch"),
            (response(b"x" * 350001, MIRROR + PACKAGE), "oversized"),
            (response(self.deb, "http://example.invalid/" + PACKAGE), "HTTPS required"),
        ):
            with self.subTest(reason=reason):
                self.network.reset_mock()
                with self.assertRaisesRegex(ValueError, reason):
                    self.install(missing(), answer)
                self.assertEqual(self.urls(), [PRIMARY + PACKAGE, MIRROR + PACKAGE])
                self.assertFalse(self.file.exists())

    def test_primary_success_and_invalid_cache_never_consult_a_mirror(self):
        self.install(response(self.deb, PRIMARY + PACKAGE))
        self.assertEqual(self.urls(), [PRIMARY + PACKAGE])
        self.file.write_bytes(b"wrong")
        self.network.reset_mock()
        with self.assertRaisesRegex(ValueError, "digest mismatch"):
            self.install()
        self.network.assert_not_called()
        self.assertEqual(self.file.read_bytes(), b"wrong")

    def test_offline_missing_cache_never_contacts_a_repository(self):
        for abi in ("x86_64", "arm64-v8a"):
            with self.subTest(abi=abi), self.assertRaisesRegex(SystemExit, "Cache missing"):
                prepare.build(SimpleNamespace(abi=abi, offline=True), self.root, self.root)
        self.network.assert_not_called()


class PythonLayerDownloadTest(unittest.TestCase):
    AUTH = "https://auth.docker.io/token?service=registry.docker.io&scope=repository:library/python:pull"
    INDEX = "https://registry-1.docker.io/v2/library/python/"

    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.cache = Path(tmp.name)
        self.layers = [b"first", b"second"]
        self.digests = [hashlib.sha256(data).hexdigest() for data in self.layers]
        self.manifest = json.dumps({"layers": [{"digest": "sha256:" + key} for key in self.digests]}).encode()
        self.lock = "sha256:" + hashlib.sha256(self.manifest).hexdigest()
        self.sources = {"ociManifest": self.lock, "ociLayers": self.digests}
        self.urls = [self.INDEX + "blobs/sha256:" + sha for sha in self.digests]
        self.metadata = self.INDEX + "manifests/" + self.lock
        boundary = patch("urllib.request.urlopen")
        self.network = boundary.start()
        self.addCleanup(boundary.stop)

    def session(self, name, manifest=None):
        return (response(json.dumps({"token": name}).encode(), self.AUTH),
                response(self.manifest if manifest is None else manifest, self.metadata))

    def denied(self, code=401):
        error = HTTPError(self.urls[1], code, "denied", {}, io.BytesIO())
        self.addCleanup(error.close)
        return error

    def requests(self):
        return [call.args[0].full_url for call in self.network.call_args_list]

    def test_expired_anonymous_pull_rechecks_the_same_manifest_before_retrying_the_layer(self):
        self.network.side_effect = [
            *self.session("first"), response(self.layers[0], self.urls[0]), self.denied(),
            *self.session("next"), response(self.layers[1], self.urls[1]),
        ]
        prepare.python_layers(self.cache, self.sources)
        self.assertEqual(self.requests(), [
            self.AUTH, self.metadata, *self.urls, self.AUTH, self.metadata, self.urls[1],
        ])
        for key, data in zip(self.digests, self.layers):
            self.assertEqual((self.cache / (key + ".tar.gz")).read_bytes(), data)
        self.network.reset_mock()
        prepare.python_layers(self.cache, self.sources)
        self.network.assert_not_called()

    def test_first_denial_or_another_status_does_not_restart_the_pull(self):
        self.network.side_effect = [*self.session("first"), self.denied()]
        with self.assertRaises(HTTPError) as result:
            prepare.python_layers(self.cache, self.sources)
        self.assertEqual(result.exception.code, 401)
        self.assertEqual(self.requests(), [self.AUTH, self.metadata, self.urls[0]])
        self.network.reset_mock()
        self.network.side_effect = [
            *self.session("first"), response(self.layers[0], self.urls[0]), self.denied(403),
        ]
        with self.assertRaises(HTTPError) as result:
            prepare.python_layers(self.cache, self.sources)
        self.assertEqual(result.exception.code, 403)
        self.assertEqual(self.requests(), [self.AUTH, self.metadata, *self.urls])

    def test_repeated_denial_stops_after_one_retry(self):
        self.network.side_effect = [
            *self.session("first"), response(self.layers[0], self.urls[0]), self.denied(),
            *self.session("next"), self.denied(),
        ]
        with self.assertRaises(HTTPError) as result:
            prepare.python_layers(self.cache, self.sources)
        self.assertEqual(result.exception.code, 401)
        self.assertEqual(self.requests(), [
            self.AUTH, self.metadata, *self.urls, self.AUTH, self.metadata, self.urls[1],
        ])
        self.assertFalse((self.cache / (self.digests[1] + ".tar.gz")).exists())

    def test_changed_manifest_or_layer_is_never_cached_after_renewal(self):
        for changed in ("manifest", "layer"):
            with self.subTest(changed=changed), TemporaryDirectory(dir=self.cache) as tmp:
                self.network.reset_mock()
                answers = [*self.session("first"), response(self.layers[0], self.urls[0]), self.denied()]
                if changed == "manifest":
                    answers.extend(self.session("next", self.manifest + b"\n"))
                    message = "image changed"
                else:
                    answers.extend([*self.session("next"), response(b"other", self.urls[1])])
                    message = "digest mismatch"
                self.network.side_effect = answers
                with self.assertRaisesRegex(ValueError, message):
                    prepare.python_layers(Path(tmp), self.sources)
                self.assertEqual(self.requests()[-1], self.metadata if changed == "manifest" else self.urls[1])
                self.assertEqual([p.name for p in Path(tmp).iterdir()], [self.digests[0] + ".tar.gz"])

    def test_wrong_layer_list_fails_before_downloading_any_blob(self):
        self.network.side_effect = self.session("first")
        with self.assertRaisesRegex(ValueError, "image changed"):
            prepare.python_layers(self.cache, {**self.sources, "ociLayers": self.digests[::-1]})
        self.assertEqual(self.requests(), [self.AUTH, self.metadata])
