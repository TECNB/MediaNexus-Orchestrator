import json
import subprocess
import sys
import unittest
from types import SimpleNamespace
from unittest.mock import Mock, patch

from .. import manga
from ..browser import checks
from .inventory import Snapshot


DOUBLE_ROW = r'''
const extract = eval('(' + require('fs').readFileSync(0, 'utf8') + ')');
const origin = 'https://kxo.moe';
global.location = {origin};
global.document = {links: [{href:origin + '/m/c/42.htm'}], querySelectorAll: selector =>
    selector === 'input[name="bookid"]' ? [{value:'42'}, {value:'42'}] : []};
const cells = [];
const row = {querySelectorAll: selector => cells.flatMap(cell => cell.querySelectorAll(selector))};
function addCell(innerText, value, target) {
    const cell = {innerText, parentElement:row, previousElementSibling:cells[cells.length - 1],
        matches: selector => selector === 'td', closest: selector => selector === 'tr' ? row : null,
        querySelectorAll: selector => {
            if (selector === 'input[name="checkbox_vol"]') return boxes;
            if (selector === 'a[href*="getdownurl.php"]') return links;
            throw Error('unexpected selector');
        }};
    const boxes = value ? [{value, parentElement:cell, matches:() => false,
                            closest:selector => selector === 'td' ? cell : null}] : [];
    const links = target ? [{href:origin + '/getdownurl.php?b=42&v=' + target + '&mobi=2&vip=0'}] : [];
    cells.push(cell);
}
addCell('卷 01 13.0M (107頁)', null, '7054');
addCell('', '7054');
addCell('卷 02\n 8.5M (96頁)');
addCell('', '3186', '3186');
const boxes = row.querySelectorAll('input[name="checkbox_vol"]');
const paired = extract(boxes);
cells[2].innerText = '8.5M (96頁)';
const noLabel = extract(boxes);
cells[3].previousElementSibling = cells[1];
process.stdout.write(JSON.stringify([paired, noLabel, extract(boxes)]));
'''


class DetailTest(unittest.TestCase):
    def setUp(self):
        self.page = Mock(url=manga.ORIGIN + '/c/42.htm')
        self.page.title.return_value = '合成'
        self.page.evaluate.return_value = True
        self.page.get_by_role.return_value.count.return_value = 0
        self.boxes = self.page.locator.return_value
        self.boxes.count.return_value = 0
        self.data = dict(books=['42', '42'], references=['42'], rows=[dict(
            volume='7054', label='卷 01', description='13.0M', links=[], disabled=False)])
        self.boxes.evaluate_all.return_value = self.data
        login = patch.object(manga, 'check_login')
        inventory = patch.object(manga, 'read_inventory', return_value=Snapshot(False))
        self.login = login.start()
        self.stock = inventory.start()
        self.addCleanup(login.stop)
        self.addCleanup(inventory.stop)

    def parse(self):
        return manga.parse_open_detail(self.page, '42', remaining=30000000)

    def rejected(self, code):
        with self.assertRaises(checks.Failure) as caught:
            self.parse()
        self.assertEqual(caught.exception.code, code)

    def test_double_row_runs_browser_extractor(self):
        script_results = []

        def extract(script):
            script_results.extend(json.loads(subprocess.check_output(
                ['node', '-e', DOUBLE_ROW], input=script, text=True, timeout=5)))
            return script_results[0]

        self.boxes.evaluate_all.side_effect = extract
        items = self.parse()['volumes']
        self.assertEqual([(item['itemId'], item['label'], item['sizeBytes']) for item in items], [
            ('KXO:42:7054', '卷 01', 13 * 1024**2), ('KXO:42:3186', '卷 02', 8704 * 1024)])
        paired, no_label, wrong_neighbor = script_results
        self.assertEqual([entry['links'] for entry in paired['rows']], [
            [f'{manga.ORIGIN}/getdownurl.php?b=42&v={volume}&mobi=2&vip=0'] for volume in ('7054', '3186')])
        self.boxes.evaluate_all.side_effect = None
        paired['rows'][0]['links'] = paired['rows'][1]['links']
        for invalid in (no_label, wrong_neighbor, paired):
            self.boxes.evaluate_all.return_value = invalid
            self.rejected('SEARCH_PARSE')
        self.stock.assert_called_once_with('42')

    def test_only_verified_detail_failures_are_recoverable(self):
        for change in (dict(books=['42', '43']), dict(references=['43']), dict(rows=[None]),
                       dict(rows=self.data['rows'] * 2), dict(rows=[])):
            self.boxes.evaluate_all.return_value = dict(self.data, **change)
            self.rejected('SEARCH_PARSE')
            self.login.assert_called_once_with(self.page)
            self.login.reset_mock()
        class BrowserTimeout(Exception):
            pass
        self.boxes.first.wait_for.side_effect = BrowserTimeout()
        api = SimpleNamespace(TimeoutError=BrowserTimeout)
        with patch.dict(sys.modules, {'playwright.sync_api': api}):
            self.rejected('NAVIGATION')
        self.login.assert_called_once_with(self.page)
        self.stock.assert_not_called()

    def test_detail_recovery_does_not_mask_login_or_drift(self):
        self.boxes.first.wait_for.side_effect = TimeoutError()
        for code in ('LOGIN_REQUIRED', 'CHALLENGE', 'ORIGIN_REJECTED', 'LOGIN_TIMEOUT', 'NAVIGATION'):
            self.login.side_effect = checks.Failure(code)
            self.rejected('LOGIN_UNKNOWN' if code == 'NAVIGATION' else code)
        self.login.reset_mock()

        def redirect(**kwargs):
            self.page.url = destination
            raise TimeoutError()

        self.boxes.first.wait_for.side_effect = redirect
        for destination, code in (('https://example.invalid/c/42.htm', 'ORIGIN_REJECTED'),
                                  (manga.ORIGIN + '/login', 'LOGIN_REQUIRED'), (manga.ORIGIN + '/c/43.htm', None)):
            self.page.url = manga.ORIGIN + '/c/42.htm'
            if code:
                self.rejected(code)
            else:
                with self.assertRaises(ValueError) as caught:
                    self.parse()
                self.assertNotIsInstance(caught.exception, checks.Failure)
        self.login.assert_not_called()

    def test_inventory_and_charge_fail_closed(self):
        for failure in (ValueError('inventory'), TimeoutError('inventory')):
            self.stock.side_effect = failure
            with self.assertRaises(type(failure)) as caught:
                self.parse()
            self.assertIs(caught.exception, failure)
        self.stock.side_effect = None
        self.stock.return_value = Mock()
        self.stock.return_value.get.side_effect = ValueError('stock lookup')
        with self.assertRaisesRegex(ValueError, 'stock lookup'):
            self.parse()
        self.data['rows'] = [None]
        grant = Mock()
        with patch.object(manga, 'visit'), self.assertRaises(ValueError) as caught:
            manga.authorize(self.page, dict(source='KXO', itemId='KXO:42:7054'), grant)
        self.assertNotIsInstance(caught.exception, checks.Failure)
        self.login.assert_called_once_with(self.page)
        grant.assert_not_called()
        self.page.request.get.assert_not_called()

    def test_detail_extractor_handles_completed_tag_and_nonstandard_extra(self):
        script = DOUBLE_ROW.replace(
            "addCell('卷 01 13.0M (107頁)', null, '7054');",
            "addCell('卷 10 109.6M (181頁) [完結]', null, '1010');"
        ).replace(
            "addCell('', '7054');",
            "addCell('', '1010');"
        ).replace(
            "addCell('卷 02\\n 8.5M (96頁)');",
            "addCell('可愛繪本 0.8M (15頁)');"
        ).replace(
            "addCell('', '3186', '3186');",
            "addCell('', '2001', '2001');"
        )

        def extract(source):
            return json.loads(subprocess.check_output(
                ['node', '-e', script], input=source, text=True, timeout=5))[0]

        self.boxes.evaluate_all.side_effect = extract
        items = self.parse()['volumes']
        self.assertEqual([(item['itemId'], item['label'], item['group']) for item in items], [
            ('KXO:42:1010', '卷 10', 'VOLUME'),
            ('KXO:42:2001', '可愛繪本', 'EXTRA'),
        ])
