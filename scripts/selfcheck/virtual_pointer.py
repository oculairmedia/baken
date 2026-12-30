"""Headless sway has no mouse. Bind zwlr_virtual_pointer_v1 on its private socket."""
import os
import socket
import struct
import time


def receive(sock, count):
    data = bytearray()
    while len(data) < count:
        chunk = sock.recv(count - len(data))
        if not chunk:
            raise OSError('Wayland socket closed during event')
        data.extend(chunk)
    return bytes(data)


class Pointer:
    def __init__(self):
        self.sock = socket.socket(socket.AF_UNIX)
        self.sock.settimeout(3)
        self.sock.connect(os.path.join(os.environ['XDG_RUNTIME_DIR'], os.environ['WAYLAND_DISPLAY']))
        self.request(1, 1, 2)  # wl_display.get_registry
        self.request(1, 0, 3)  # sync after globals
        found = False
        while True:
            obj, header = struct.unpack('II', receive(self.sock, 8))
            data = receive(self.sock, (header >> 16) - 8)
            if obj == 3:
                break
            if obj == 2 and data[8:-4].rstrip(b'\0') == b'zwlr_virtual_pointer_manager_v1':
                self.request(2, 0, data[:-4], 1, 4)  # registry.bind version 1
                found = True
        if not found:
            raise OSError('sway does not expose virtual pointers')
        self.request(4, 0, 0, 5)  # create_virtual_pointer, default seat
        time.sleep(.3)

    def request(self, obj, opcode, *args):
        payload = b''.join(struct.pack('I', x) if isinstance(x, int) else x for x in args)
        self.sock.sendall(struct.pack('II', obj, (8 + len(payload)) << 16 | opcode) + payload)

    def click(self, x, y, width=1440, height=998):
        self.event(1, x, y, width, height)  # motion_absolute
        for state in (1, 0):
            self.event(2, 272, state)  # BTN_LEFT

    def event(self, opcode, *args):
        self.request(5, opcode, int(time.monotonic() * 1000) & 0xffffffff, *args)
        self.request(5, 4)  # frame
        time.sleep(.15)
