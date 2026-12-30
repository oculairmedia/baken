import unittest
from unittest.mock import Mock

from virtual_pointer import receive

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

    def test_partial_ocr(self):
        for label in ('attach image', 'open canvas'):
            self.assertTrue(verdict('message ' + label, label, 'message').startswith('environment:'))
            self.assertTrue(verdict('message', label, 'message ' + label).startswith('fail:'))
            self.assertEqual(verdict('message', label, 'message'), 'pass')

    def test_split_header_and_eof(self):
        sock = Mock()
        sock.recv.side_effect = [b'abc', b'defgh', b'abc', b'']
        self.assertEqual(receive(sock, 8), b'abcdefgh')
        with self.assertRaises(OSError):
            receive(sock, 8)
