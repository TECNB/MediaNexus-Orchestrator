import unittest

from .catalog import remaining_bytes


HEADER = 'VIP開通日期 未知 VIP期限至 未知 VIP額度：每月 '
USAGE = '本月已用免費額度：3.0M，本月已經用VIP額度：8.0M'
OTHER = 'Example7每月額度：12.0M，剩餘：9.0M，'
VIP = 'VIP每月額度：10.0M，剩餘：2.0M'
EXTRA = '，額外額度剩餘：4.0M'
GROUPED = HEADER + USAGE + OTHER + VIP + EXTRA


class QuotaTests(unittest.TestCase):
    def test_settings_label_requires_a_separate_table_cell(self):
        for row in ('登錄郵箱：\t未設定', '設定\t　登錄郵箱:　\t未設定'):
            self.assertEqual(remaining_bytes(row + '\n' + GROUPED, require_usage=True), 2 * 1024**2)
        for row in ('請登錄郵箱：\t未設定', '登錄郵箱：請確認\t未設定', '登錄郵箱： 未設定',
                    '登錄郵箱：\t未設定\n登錄', '登錄郵箱：\t請登入', '登录邮箱：\t未設定'):
            with self.subTest(row=row):
                self.assertIsNone(remaining_bytes(row + '\n' + GROUPED, require_usage=True))

    def test_grouped_quota_uses_only_vip_balance(self):
        for body in (GROUPED, GROUPED.replace('Example7', '\nSample23 ')):
            with self.subTest(body=body):
                self.assertEqual(remaining_bytes(body, require_usage=True), 2 * 1024**2)
        fractional = GROUPED.replace('8.0M', '8.7M').replace('：2.0M', '：1.3M')
        self.assertEqual(remaining_bytes(fractional, require_usage=True), 13 * 1024**2 // 10)
        exhausted = GROUPED.replace('8.0M', '10.0M').replace('：2.0M', '：0.0M')
        self.assertEqual(remaining_bytes(exhausted, require_usage=True), 0)

    def test_direct_label_and_separate_free_balance(self):
        for verb in ('本月已用', '本月已經用', '本月已｜用'):
            body = HEADER + verb + 'VIP額度：8.0M' + VIP + '，免費每月額度：12.0M，剩餘：9.0M' + EXTRA
            self.assertEqual(remaining_bytes(body, require_usage=True), 2097152)

    def test_rejects_false_units_and_partial_groups(self):
        for label in ('BExample7', 'iBExample7', 'MExample7', '2Example7', 'Example', '7', 'Example7X', 'B1', ''):
            with self.subTest(label=label):
                self.assertIsNone(remaining_bytes(GROUPED.replace('Example7', label), require_usage=True))
        for body in (GROUPED.replace(OTHER, 'Example7'), GROUPED.replace(OTHER, 'B'), GROUPED.replace(EXTRA, ''),
                     GROUPED.replace('本月已用免費額度：3.0M，', ''), GROUPED.replace('9.0M', '9.0MB'),
                     GROUPED.replace('2.0M，額外', '2.0MB，額外'), GROUPED.replace('4.0M', '4.0MB'),
                     GROUPED.replace('9.0M', '13.0M'), GROUPED.replace(OTHER, '，剩餘：9.0M，')):
            with self.subTest(body=body):
                self.assertIsNone(remaining_bytes(body, require_usage=True))

    def test_rejects_missing_duplicate_or_inconsistent_vip(self):
        for body in (GROUPED.replace(USAGE, ''), GROUPED.replace(VIP, ''), GROUPED + USAGE,
                     GROUPED + VIP, GROUPED + EXTRA, GROUPED.replace(OTHER, OTHER * 2),
                     GROUPED.replace('8.0M', '1.0M'), GROUPED.replace('：2.0M', '：9.0M'),
                     GROUPED.replace(VIP, VIP + '，剩餘：2.0M'), GROUPED + '登入'):
            with self.subTest(body=body):
                self.assertIsNone(remaining_bytes(body, require_usage=True))
