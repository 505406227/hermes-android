"""Validate public Termux downloads with a synthetic archive and no network."""

import hashlib
import io
import json
import sys
import tarfile
import unittest
import zipfile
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


class ConnectorAndAnthropicPackagingTest(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.work = self.root / "work"
        self.cache = self.root / "cache"
        self.cache.mkdir()
        catalog_dir = self.work / "source/plugin-catalog"
        catalog_dir.mkdir(parents=True)
        self.catalog = catalog_dir / f"{prepare.CONNECTOR_NAME}.yaml"
        self.write_catalog()
        self.manifest = b"name: hermes-mobile-app-connector\nkind: platform\nversion: \"2.0.4\"\n"
        self.privacy = b"# synthetic privacy\n"
        self.dashboard_manifest = json.dumps({
            "name": prepare.CONNECTOR_NAME,
            "version": prepare.CONNECTOR_VERSION,
            "api": "plugin_api.py",
        }).encode("utf-8")
        self.dashboard_api = b"router = None\n"
        self.archive = self.make_zip()
        self.spec = {
            prepare.CONNECTOR_SOURCE_KEY: {
                "length": len(self.archive),
                "sha256": hashlib.sha256(self.archive).hexdigest(),
                "url": f"https://codeload.github.com/NousResearch/hermes-official-plugins/zip/{prepare.CONNECTOR_REV}",
            }
        }
        self.archive_file = self.cache / prepare.CONNECTOR_SOURCE_KEY
        self.archive_file.parent.mkdir(parents=True, exist_ok=True)
        self.archive_file.write_bytes(self.archive)

    def write_catalog(self, sha=prepare.CONNECTOR_REV, version=prepare.CONNECTOR_VERSION):
        self.catalog.write_text(
            f"name: {prepare.CONNECTOR_NAME}\n"
            f"repo: {prepare.CONNECTOR_REPO}\n"
            f"sha: {sha}\n"
            f"subdir: {prepare.CONNECTOR_NAME}\n"
            f'version: "{version}"\n',
            encoding="utf-8",
        )

    def make_zip(self, manifest=None, privacy=None, dashboard_manifest=None, dashboard_api=None,
                 extra_entries=(), comment=None):
        buf = io.BytesIO()
        prefix = f"hermes-official-plugins-{prepare.CONNECTOR_REV}/{prepare.CONNECTOR_NAME}/"
        with zipfile.ZipFile(buf, "w") as z:
            z.comment = prepare.CONNECTOR_REV.encode("ascii") if comment is None else comment
            z.writestr(f"hermes-official-plugins-{prepare.CONNECTOR_REV}/LICENSE", b"MIT License\n")
            z.writestr(f"hermes-official-plugins-{prepare.CONNECTOR_REV}/other-plugin/skip.py", b"x")
            z.writestr(prefix + "plugin.yaml", self.manifest if manifest is None else manifest)
            z.writestr(prefix + "push/privacy.py", self.privacy if privacy is None else privacy)
            z.writestr(prefix + "__init__.py", b"def register(ctx): pass\n")
            z.writestr(
                prefix + "dashboard/manifest.json",
                self.dashboard_manifest if dashboard_manifest is None else dashboard_manifest,
            )
            z.writestr(
                prefix + "dashboard/plugin_api.py",
                self.dashboard_api if dashboard_api is None else dashboard_api,
            )
            for name, data, attr in extra_entries:
                info = zipfile.ZipInfo(name)
                if attr is not None:
                    info.external_attr = attr
                z.writestr(info, data)
        return buf.getvalue()

    def test_export_wheels_requests_anthropic_extra_and_97_wheels(self):
        calls = []

        def fake_run(cmd, env=None, check=None, stdout=None):
            calls.append(cmd)
            if "export" in cmd:
                Path(cmd[cmd.index("-o") + 1]).write_text("", encoding="utf-8")
            elif "install" in cmd:
                target = Path(cmd[cmd.index("--target") + 1])
                target.mkdir(parents=True, exist_ok=True)
                for idx in range(97):
                    (target / f"pkg{idx}-1.0.dist-info").mkdir()

        with patch("prepare.subprocess.run", side_effect=fake_run):
            prepare.export_wheels(self.work, {"cpTarget": "aarch64-manylinux_2_36"}, self.cache, offline=True)
        export_cmd = calls[0]
        extras = [export_cmd[i + 1] for i, token in enumerate(export_cmd) if token == "--extra"]
        self.assertEqual(extras, ["mcp", "documents", "anthropic"])
        self.assertIn("--offline", calls[1])

        def fake_run_95(cmd, env=None, check=None, stdout=None):
            if "install" in cmd:
                target = Path(cmd[cmd.index("--target") + 1])
                for existing in target.glob("*.dist-info"):
                    existing.rmdir()
                for idx in range(95):
                    (target / f"pkg{idx}-1.0.dist-info").mkdir()

        with patch("prepare.subprocess.run", side_effect=fake_run_95), \
                self.assertRaisesRegex(ValueError, "unexpected Python dependency count"):
            prepare.export_wheels(self.work, {"cpTarget": "aarch64-manylinux_2_36"}, self.cache, offline=True)

    def test_export_connector_extracts_verified_plugin_and_license_offline(self):
        comp = self.root / "component-sources.json"
        comp.write_text(json.dumps(self.spec), encoding="utf-8")
        with patch.object(prepare, "ROOT", self.root), \
                patch.object(prepare, "CONNECTOR_MANIFEST_SHA256", hashlib.sha256(self.manifest).hexdigest()), \
                patch.object(prepare, "CONNECTOR_PRIVACY_SHA256", hashlib.sha256(self.privacy).hexdigest()), \
                patch.object(prepare, "CONNECTOR_DASHBOARD_MANIFEST_SHA256",
                             hashlib.sha256(self.dashboard_manifest).hexdigest()), \
                patch.object(prepare, "CONNECTOR_DASHBOARD_API_SHA256",
                             hashlib.sha256(self.dashboard_api).hexdigest()), \
                patch("urllib.request.urlopen", side_effect=AssertionError("unexpected network call")):
            prepare.export_connector(self.work, self.cache, offline=True)
        dest = self.work / "source/plugins" / prepare.CONNECTOR_NAME
        self.assertEqual((dest / "plugin.yaml").read_bytes(), self.manifest)
        self.assertEqual((dest / "push/privacy.py").read_bytes(), self.privacy)
        self.assertEqual((dest / "dashboard/manifest.json").read_bytes(), self.dashboard_manifest)
        self.assertEqual((dest / "dashboard/plugin_api.py").read_bytes(), self.dashboard_api)
        self.assertEqual((dest / "LICENSE").read_bytes(), b"MIT License\n")
        self.assertFalse((self.work / "source/plugins/other-plugin").exists())

    def test_export_connector_rejects_tampered_manifest_privacy_catalog_and_traversal(self):
        cases = (
            ("manifest", self.make_zip(manifest=b"tampered"), prepare.CONNECTOR_REV, prepare.CONNECTOR_VERSION, "manifest"),
            ("privacy", self.make_zip(privacy=b"tampered"), prepare.CONNECTOR_REV, prepare.CONNECTOR_VERSION, "privacy"),
            ("dashboard_manifest", self.make_zip(dashboard_manifest=b"{}"), prepare.CONNECTOR_REV,
             prepare.CONNECTOR_VERSION, "dashboard manifest"),
            ("dashboard_api", self.make_zip(dashboard_api=b"tampered"), prepare.CONNECTOR_REV,
             prepare.CONNECTOR_VERSION, "dashboard API"),
            ("catalog", self.archive, "0" * 40, prepare.CONNECTOR_VERSION, "catalog"),
            (
                "traversal",
                self.make_zip(extra_entries=((
                    f"hermes-official-plugins-{prepare.CONNECTOR_REV}/{prepare.CONNECTOR_NAME}/../evil.py",
                    b"x",
                    None,
                ),)),
                prepare.CONNECTOR_REV,
                prepare.CONNECTOR_VERSION,
                "unexpected connector path",
            ),
            (
                "symlink",
                self.make_zip(extra_entries=((
                    f"hermes-official-plugins-{prepare.CONNECTOR_REV}/{prepare.CONNECTOR_NAME}/link.py",
                    b"target",
                    0o120777 << 16,
                ),)),
                prepare.CONNECTOR_REV,
                prepare.CONNECTOR_VERSION,
                "unexpected connector path",
            ),
        )
        for label, raw, sha, version, pattern in cases:
            with self.subTest(label=label), TemporaryDirectory(dir=self.root) as tmp:
                work = Path(tmp) / "work"
                catalog_dir = work / "source/plugin-catalog"
                catalog_dir.mkdir(parents=True)
                (catalog_dir / f"{prepare.CONNECTOR_NAME}.yaml").write_text(
                    f"name: {prepare.CONNECTOR_NAME}\nrepo: {prepare.CONNECTOR_REPO}\n"
                    f'sha: {sha}\nsubdir: {prepare.CONNECTOR_NAME}\nversion: "{version}"\n',
                    encoding="utf-8",
                )
                cache = Path(tmp) / "cache"
                zpath = cache / prepare.CONNECTOR_SOURCE_KEY
                zpath.parent.mkdir(parents=True)
                zpath.write_bytes(raw)
                spec = {
                    prepare.CONNECTOR_SOURCE_KEY: {
                        "length": len(raw),
                        "sha256": hashlib.sha256(raw).hexdigest(),
                        "url": f"https://codeload.github.com/NousResearch/hermes-official-plugins/zip/{prepare.CONNECTOR_REV}",
                    }
                }
                (Path(tmp) / "component-sources.json").write_text(json.dumps(spec), encoding="utf-8")
                with patch.object(prepare, "ROOT", Path(tmp)), \
                        patch.object(prepare, "CONNECTOR_MANIFEST_SHA256", hashlib.sha256(self.manifest).hexdigest()), \
                        patch.object(prepare, "CONNECTOR_PRIVACY_SHA256", hashlib.sha256(self.privacy).hexdigest()), \
                        patch.object(prepare, "CONNECTOR_DASHBOARD_MANIFEST_SHA256",
                                     hashlib.sha256(self.dashboard_manifest).hexdigest()), \
                        patch.object(prepare, "CONNECTOR_DASHBOARD_API_SHA256",
                                     hashlib.sha256(self.dashboard_api).hexdigest()), \
                        self.assertRaisesRegex(ValueError, pattern):
                    prepare.export_connector(work, cache, offline=True)

    def test_export_connector_offline_missing_cache_fails_without_network(self):
        self.archive_file.unlink()
        comp = self.root / "component-sources.json"
        comp.write_text(json.dumps(self.spec), encoding="utf-8")
        with patch.object(prepare, "ROOT", self.root), \
                patch("urllib.request.urlopen", side_effect=AssertionError("unexpected network call")), \
                self.assertRaisesRegex(SystemExit, "Cache missing"):
            prepare.export_connector(self.work, self.cache, offline=True)
