import unittest

from click_menu import verdict


class ClickMenuTest(unittest.TestCase):
    def test_no_composer_is_environment(self):
        self.assertTrue(verdict('', '', '').startswith('environment:'))

    def test_invisible_sheet_fails(self):
        self.assertEqual(verdict('message', 'message', 'message'), 'fail: add menu invisible')

    def test_open_and_dismiss(self):
        menu = 'add to message attach image open canvas'
        self.assertEqual(verdict('message', menu, 'message'), 'pass')
        self.assertTrue(verdict('message', menu, menu).startswith('fail:'))
