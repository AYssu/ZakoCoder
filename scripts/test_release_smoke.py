import argparse
import hashlib
import json
from pathlib import Path
import tempfile
import subprocess
import unittest
import xml.etree.ElementTree as ET
from unittest.mock import patch, MagicMock

import release_smoke


class SmokeSafetyTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.apk = self.root / 'fixture.apk'
        self.apk.write_bytes(b'fixture-not-an-apk')
        self.args = argparse.Namespace(serial='physical-fixture', apk=self.apk, comparison_apk=None,
                                      aapt=self.root / 'aapt', output=self.root / 'evidence')

    def test_never_operates_or_screenshots_a_physical_device(self):
        with patch.object(release_smoke, 'inspect_apk', return_value={}), \
             patch.object(release_smoke, 'certificate_digest', return_value='a'*64), \
             patch.object(release_smoke, 'Device') as device:
            with self.assertRaisesRegex(ValueError, 'dedicated Android emulator'):
                release_smoke.run(self.args)
            device.return_value.shell.assert_not_called()
            device.return_value.adb.assert_not_called()
            device.return_value.shot.assert_not_called()
        report = json.loads((self.args.output / 'report.json').read_text())
        self.assertEqual('failed', report['status'])
        self.assertEqual(hashlib.sha256(self.apk.read_bytes()).hexdigest(), report['apkSha256'])

    def test_existing_emulator_install_is_preserved_without_screenshot(self):
        self.args.serial = 'emulator-5554'
        with patch.object(release_smoke, 'inspect_apk', return_value={}), \
             patch.object(release_smoke, 'certificate_digest', return_value='a'*64), \
             patch.object(release_smoke, 'Device') as device:
            device.return_value.shell.side_effect = ['1', '35', 'fixture-fingerprint', 'package:dev.zakocoder.app']
            with self.assertRaisesRegex(ValueError, 'already contain'):
                release_smoke.run(self.args)
            device.return_value.adb.assert_not_called()
            device.return_value.shot.assert_not_called()

    def test_saved_model_ack_ignores_editor_text_and_waits_for_catalog_action(self):
        profile = 'beta-config-regression'
        device = release_smoke.Device('emulator-5554', self.root)
        description = device.labels['ai_models_edit_named'].replace('%1$s', profile)
        editor = ET.Element('hierarchy')
        ET.SubElement(editor, 'node', {'text': profile, 'class': 'android.widget.EditText',
                                     'enabled': 'true', 'bounds': '[0,0][200,60]'})
        # Even an ordinary text label matching the action description must not
        # replace the catalog action's actual accessibility description.
        ET.SubElement(editor, 'node', {'text': description, 'enabled': 'true', 'bounds': '[0,60][200,120]'})
        catalog = ET.Element('hierarchy')
        action = ET.SubElement(catalog, 'node', {'content-desc': description, 'clickable': 'true',
                                               'enabled': 'true', 'bounds': '[0,0][200,60]'})
        with patch.object(device, 'dump', side_effect=[editor, catalog]) as dump, \
             patch.object(release_smoke.time, 'sleep') as pause:
            self.assertIs(action, device.saved_model_card(profile))
            self.assertEqual(2, dump.call_count)
            pause.assert_called_once()
        with patch.object(device, 'dump', return_value=editor), \
             patch.object(release_smoke.time, 'monotonic', side_effect=[0, 0, 46]), \
             patch.object(release_smoke.time, 'sleep'):
            with self.assertRaisesRegex(RuntimeError, 'Expected visible UI label'):
                device.saved_model_card(profile)

    def test_primary_navigation_opens_drawer_before_selecting_destination(self):
        device = release_smoke.Device('emulator-5554', self.root)
        self.assertEqual('打开导航', device.labels['app_navigation_open'])
        for target in ('nav_settings', 'nav_workspace'):
            with self.subTest(target=target), patch.object(device, 'click') as click:
                device.navigate(target)
                self.assertEqual([
                    unittest.mock.call('app_navigation_open', description_only=True),
                    unittest.mock.call(target),
                ], click.call_args_list)
        with patch.object(device, 'click', side_effect=RuntimeError('drawer missing')) as click:
            with self.assertRaisesRegex(RuntimeError, 'drawer missing'):
                device.navigate('nav_settings')
            self.assertEqual(1, click.call_count)

    def test_full_environment_must_reach_ready_before_project_work(self):
        device = MagicMock()
        device.labels = {'bundle_ready': '已就绪'}
        report = {'checks': []}
        release_smoke.prepare_full_environment(device, 'full', report)
        self.assertEqual([unittest.mock.call('nav_environment'), unittest.mock.call('drawer_manage_workspaces', from_utility=True)], device.navigate.call_args_list)
        device.find.assert_called_once_with('已就绪', scroll='up', timeout=3)
        self.assertIn('full-bundled-ubuntu-ready-through-real-ui', report['checks'])
        device.reset_mock()
        with patch.object(device, 'find', side_effect=RuntimeError('not ready')):
            with self.assertRaisesRegex(RuntimeError, 'not ready'):
                release_smoke.prepare_full_environment(device, 'full', {'checks': []})
        device.navigate.assert_called_once_with('nav_environment')

    def test_first_run_setup_waits_for_each_page_and_never_installs_optional_tools(self):
        device = MagicMock()
        titles = ('setup_purpose_title', 'setup_environment_title', 'setup_model_title',
                  'setup_skills_title', 'setup_packages_title', 'setup_permissions_title', 'setup_ready_title')
        device.labels = {key: key for key in (*titles, 'app_navigation_open')}
        report = {'checks': []}
        release_smoke.complete_onboarding(device, report)
        expected = []
        for index, title in enumerate(titles):
            expected += [unittest.mock.call.find(title), unittest.mock.call.click(
                'setup_enter' if index == 6 else 'setup_continue')]
        expected += [unittest.mock.call.find('app_navigation_open', description_only=True)]
        self.assertEqual(expected, device.mock_calls)
        self.assertIn('first-run-setup-completed-without-optional-downloads', report['checks'])

    def test_full_environment_initializes_missing_bundled_image_and_fails_if_not_ready(self):
        device = MagicMock()
        device.labels = {'bundle_ready': '已就绪'}
        report = {'checks': []}
        device.find.side_effect = [RuntimeError('not installed'), None]
        release_smoke.prepare_full_environment(device, 'full', report)
        device.click.assert_called_once_with('bundled_runtime_initialize', scroll='up')
        self.assertEqual([unittest.mock.call('已就绪', scroll='up', timeout=3),
                          unittest.mock.call('已就绪', scroll='up', timeout=180)], device.find.call_args_list)
        device.reset_mock()
        device.find.side_effect = RuntimeError('not ready')
        with self.assertRaisesRegex(RuntimeError, 'not ready'):
            release_smoke.prepare_full_environment(device, 'full', {'checks': []})
        device.navigate.assert_called_once_with('nav_environment')

    def test_workspace_file_navigation_uses_named_browse_action(self):
        device = MagicMock()
        device.labels = {'home_project_actions': 'Actions for %1$s',
                         'browse_project': 'Browse %1$s'}
        release_smoke.open_workspace_files(device, 'owned-smoke-workspace')
        self.assertEqual([unittest.mock.call.navigate('drawer_manage_workspaces', from_utility=False),
                          unittest.mock.call.find('Actions for owned-smoke-workspace', click=True, description_only=True),
                          unittest.mock.call.click('Browse owned-smoke-workspace')], device.mock_calls)

    def test_utility_navigation_closes_cover_before_selecting_retained_drawer(self):
        device = release_smoke.Device('emulator-5554', self.root)
        with patch.object(device, 'click') as click:
            device.navigate('drawer_manage_workspaces', from_utility=True)
        self.assertEqual([unittest.mock.call('close', description_only=True),
                          unittest.mock.call('drawer_manage_workspaces')], click.call_args_list)
        device = MagicMock()
        device.labels = {'home_project_actions': 'Actions for %1$s',
                         'browse_project': 'Browse %1$s'}
        release_smoke.open_workspace_files(device, 'saved-workspace', from_utility=True)
        device.navigate.assert_called_once_with('drawer_manage_workspaces', from_utility=True)

    def test_environment_ready_search_scrolls_toward_hidden_first_card(self):
        device = release_smoke.Device('emulator-5554', self.root)
        tools = ET.fromstring('<hierarchy><node text="工具包" enabled="true" bounds="[0,100][1080,300]" /></hierarchy>')
        ready = ET.fromstring('<hierarchy><node text="已就绪" enabled="true" bounds="[800,100][1000,180]" /></hierarchy>')
        with patch.object(device, 'dump', side_effect=[tools, ready]), \
                patch.object(device, 'shell', return_value='Physical size: 1080x2400') as shell, \
                patch.object(release_smoke.time, 'sleep'):
            self.assertEqual('已就绪', device.find('已就绪', scroll='up').get('text'))
        self.assertEqual([
            unittest.mock.call('wm', 'size'),
            unittest.mock.call('input', 'swipe', 540, 840, 540, 1776, 250),
        ], shell.call_args_list)

    def test_edition_switch_rejects_wrong_identity_abi_or_certificate(self):
        identity = {'package': 'dev.zakocoder.app', 'versionName': '1.2.3', 'versionCode': 1009, 'nativeAbis': ['x86_64']}
        arguments = (Path('lite.apk'), Path('full.apk'), Path('/tools/aapt'))
        with patch.object(release_smoke, 'inspect_apk', side_effect=[identity, identity | {'versionCode': 1008}]):
            with self.assertRaisesRegex(ValueError, 'preserve package'):
                release_smoke.validate_edition_switch(*arguments)
        for signer, succeeds in [('a', True), ('b', False)]:
            with self.subTest(signer=signer), patch.object(release_smoke, 'inspect_apk', side_effect=[identity, identity]), \
                    patch.object(release_smoke, 'apk_edition', side_effect=lambda apk: 'lite' if apk.name == 'lite.apk' else 'full'), \
                    patch('distribution.inspect', side_effect=[{'certificateSha256': 'a'}, {'certificateSha256': signer}]):
                if succeeds:
                    self.assertEqual({'certificateSha256': 'a'}, release_smoke.validate_edition_switch(*arguments))
                else:
                    with self.assertRaisesRegex(ValueError, 'certificates differ'):
                        release_smoke.validate_edition_switch(*arguments)

    def test_edition_switch_uses_replace_install_and_checks_saved_source_and_model(self):
        device = MagicMock()
        device.adb.return_value = 'Success'
        device.last_xml = 'saved-source-marker'
        report = {'checks': []}
        with patch.object(release_smoke, 'apk_edition', return_value='lite'):
            release_smoke.verify_edition_switch(device, Path('lite.apk'), 'test-project', 'saved-source-marker', 'saved-profile', report)
        device.adb.assert_called_once_with('install', '-r', '--no-incremental', 'lite.apk')
        device.saved_model_card.assert_called_once_with('saved-profile')
        device.navigate.assert_any_call('drawer_manage_workspaces', from_utility=True)
        self.assertIn('switch-to-lite-project-source-and-model-configuration-retained', report['checks'])
        device.last_xml = 'different source'
        with patch.object(release_smoke, 'apk_edition', return_value='lite'):
            with self.assertRaisesRegex(RuntimeError, 'did not survive'):
                release_smoke.verify_edition_switch(device, Path('lite.apk'), 'test-project', 'saved-source-marker', 'saved-profile', {'checks': []})

    def test_text_input_never_sends_back_or_infers_keyboard_visibility(self):
        device = release_smoke.Device('emulator-5554', self.root)
        with patch.object(device, 'find') as find, patch.object(device, 'shell') as shell:
            device.text('ai_model', 'smoke-model', scroll=True)
        label = device.labels['ai_model']
        self.assertEqual([unittest.mock.call(label, click=True, scroll=True, editable=True),
                          unittest.mock.call(label, editable=True, focused=True, timeout=5)], find.call_args_list)
        self.assertEqual([
            unittest.mock.call('input', 'keycombination', 113, 29),
            unittest.mock.call('input', 'keyevent', 67),
            unittest.mock.call('input', 'text', 'smoke-model'),
        ], shell.call_args_list)

    def test_text_input_scrolls_clipped_field_and_waits_for_its_editor_focus(self):
        device = release_smoke.Device('emulator-5554', self.root)
        label = device.labels['ai_model']
        def tree(bottom, focused):
            return ET.fromstring(f'<hierarchy><node content-desc="{label}" enabled="true" bounds="[0,100][300,{bottom}]">'
                                 f'<node class="android.widget.EditText" enabled="true" focused="{focused}" bounds="[0,120][300,180]" />'
                                 '</node></hierarchy>')
        with patch.object(device, 'dump', side_effect=[tree(150, 'false'), tree(200, 'false'), tree(200, 'true')]), \
                patch.object(device, 'shell', return_value='Physical size: 1080x2400') as shell, \
                patch.object(release_smoke.time, 'sleep'):
            device.text('ai_model', 'smoke-model', scroll=True)
        self.assertEqual([
            unittest.mock.call('wm', 'size'), unittest.mock.call('input', 'swipe', 540, 1776, 540, 840, 250),
            unittest.mock.call('input', 'tap', 150, 150),
            unittest.mock.call('input', 'keycombination', 113, 29),
            unittest.mock.call('input', 'keyevent', 67), unittest.mock.call('input', 'text', 'smoke-model'),
        ], shell.call_args_list)

    def test_text_input_does_not_type_when_target_failed_to_take_focus(self):
        device = release_smoke.Device('emulator-5554', self.root)
        with patch.object(device, 'find', side_effect=[None, RuntimeError('focus missing')]), \
                patch.object(device, 'shell') as shell:
            with self.assertRaisesRegex(RuntimeError, 'focus missing'):
                device.text('ai_model', 'smoke-model', scroll=True)
        shell.assert_not_called()

    def test_text_input_supports_compose_label_as_editor_sibling(self):
        device = release_smoke.Device('emulator-5554', self.root)
        label = device.labels['project_name']
        tree = ET.fromstring(f'<hierarchy><node class="android.widget.EditText" enabled="true" focused="true" bounds="[0,100][300,180]" />'
                             f'<node content-desc="{label}" enabled="true" bounds="[0,100][300,180]" /></hierarchy>')
        with patch.object(device, 'dump', return_value=tree), patch.object(device, 'shell') as shell:
            device.text('project_name', 'smoke-project')
        shell.assert_any_call('input', 'tap', 150, 140)
        shell.assert_any_call('input', 'text', 'smoke-project')

    def fake_emulator(self):
        device = MagicMock()
        def shell(*args):
            answers = {('getprop', 'ro.kernel.qemu'): '1', ('getprop', 'ro.build.version.sdk'): '35',
                       ('getprop', 'ro.build.fingerprint'): 'fixture', ('cmd', 'uimode', 'night'): 'Night mode: yes',
                       ('settings', 'get', 'secure', 'show_ime_with_hard_keyboard'): '0'}
            if args[:2] == ('input', 'text') and 'beta_release_smoke_' in args[2]:
                device.last_xml = args[2]
            return answers.get(args, '')
        device.shell.side_effect = shell
        device.adb.return_value = 'Success'
        return device

    def test_original_failure_survives_multiple_cleanup_failures_and_report_is_written(self):
        self.args.serial = 'emulator-5554'
        device = self.fake_emulator()
        original_shell = device.shell.side_effect
        original = subprocess.CalledProcessError(255, ['adb', 'shell', 'cmd', 'uimode', 'night', 'no'])
        def shell(*args):
            if args == ('cmd', 'uimode', 'night', 'no'):
                raise original
            if args == ('cmd', 'uimode', 'night', 'yes'):
                raise RuntimeError('restore night failed')
            if args == ('settings', 'put', 'secure', 'show_ime_with_hard_keyboard', '0'):
                raise RuntimeError('restore keyboard failed')
            return original_shell(*args)
        device.shell.side_effect = shell
        with patch.object(release_smoke, 'inspect_apk', return_value={}), \
             patch.object(release_smoke, 'certificate_digest', return_value='a'*64), \
             patch.object(release_smoke, 'Device', return_value=device):
            with self.assertRaises(subprocess.CalledProcessError) as raised:
                release_smoke.run(self.args)
        self.assertIs(original, raised.exception)
        report = json.loads((self.args.output / 'report.json').read_text())
        self.assertEqual(str(original), report['error'])
        self.assertEqual('configure-day-mode', report['stage'])
        self.assertEqual(255, report['errorStatus']['returnCode'])
        self.assertEqual(['restore-night-mode', 'restore-keyboard'], [item['stage'] for item in report['cleanupErrors']])
        self.assertEqual('failed', report['status'])

    def test_successful_smoke_with_cleanup_failure_remains_failed_and_writes_report(self):
        self.args.serial = 'emulator-5554'
        device = self.fake_emulator()
        def adb(*args, **kwargs):
            if args[0] == 'uninstall':
                raise subprocess.TimeoutExpired('adb uninstall', 45)
            return 'Success'
        device.adb.side_effect = adb
        with patch.object(release_smoke, 'inspect_apk', return_value={}), \
             patch.object(release_smoke, 'certificate_digest', return_value='a'*64), \
             patch.object(release_smoke, 'Device', return_value=device), patch.object(release_smoke.time, 'sleep'):
            with self.assertRaisesRegex(RuntimeError, 'Smoke cleanup failed'):
                release_smoke.run(self.args)
        report = json.loads((self.args.output / 'report.json').read_text())
        self.assertEqual('failed', report['status'])
        self.assertIn('project-and-saved-file-retained-after-real-force-stop', report['checks'])
        self.assertEqual('uninstall-smoke-package', report['cleanupErrors'][0]['stage'])
        self.assertEqual(45, report['cleanupErrors'][0]['timeoutSeconds'])
        device.shell.assert_any_call('settings', 'put', 'secure', 'show_ime_with_hard_keyboard', 0)
        device.shell.assert_any_call('cmd', 'uimode', 'night', 'yes')
        device.shell.assert_any_call('settings', 'put', 'secure', 'show_ime_with_hard_keyboard', '0')

    def test_manifest_mismatch_prevents_any_device_access(self):
        self.args.comparison_apk = self.apk
        first = {'package': 'dev.zakocoder.app', 'versionName': '0.1.0-beta.1', 'versionCode': 1001}
        second = dict(first, versionCode=1002)
        with patch.object(release_smoke, 'inspect_apk', side_effect=[first, second]), \
             patch.object(release_smoke, 'certificate_digest', return_value='a'*64), \
             patch.object(release_smoke, 'Device') as device:
            with self.assertRaisesRegex(ValueError, 'identity/version differs'):
                release_smoke.run(self.args)
            device.return_value.shell.assert_not_called()
            device.return_value.shot.assert_not_called()


if __name__ == '__main__':
    unittest.main()
