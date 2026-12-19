"""Keyboard and HTML selection access for the dedicated Chromium desktop."""
import ctypes as c
import time

ptr = c.c_void_p
x = c.CDLL("libX11.so.6")
xt = c.CDLL("libXtst.so.6")
gtk = c.CDLL("libgtk-3.so.0")


def call(lib, name, result, *args):
    func = getattr(lib, name)
    func.restype = result
    return func(*args)


class ClassHint(c.Structure):
    _fields_ = [("name", ptr), ("kind", ptr)]


class Desktop:
    def __init__(self):
        self.display = ptr(call(x, "XOpenDisplay", ptr, None))
        if not self.display:
            raise RuntimeError()
        gtk.gtk_init(None, None)
        self.clip = ptr(call(gtk, "gtk_clipboard_get", ptr, self.atom(b"CLIPBOARD")))
        self.focus = self.active()
        hint = ClassHint()
        if self.focus <= 1 or not x.XGetClassHint(self.display, c.c_ulong(self.focus), c.byref(hint)):
            raise RuntimeError()
        try:
            if not hint.kind or b"chrom" not in c.string_at(hint.kind).lower():
                raise RuntimeError()
        finally:
            for value in (hint.name, hint.kind):
                if value:
                    x.XFree(ptr(value))

    @staticmethod
    def atom(name):
        return ptr(call(gtk, "gdk_atom_intern", ptr, name, 0))

    def active(self):
        window, revert = c.c_ulong(), c.c_int()
        x.XGetInputFocus(self.display, c.byref(window), c.byref(revert))
        return window.value

    def key(self, *keys):
        if self.active() != self.focus:
            raise RuntimeError()
        codes = [x.XKeysymToKeycode(self.display, x.XStringToKeysym(k.encode())) for k in keys]
        for code in codes:
            xt.XTestFakeKeyEvent(self.display, code, 1, 0)
        for code in reversed(codes):
            xt.XTestFakeKeyEvent(self.display, code, 0, 0)
        x.XSync(self.display, 0)
        time.sleep(.08)

    def go(self, url):
        self.key("Control_L", "l")
        gtk.gtk_clipboard_set_text(self.clip, url.encode(), -1)
        self.key("Control_L", "v")
        for _ in range(30):
            while gtk.gtk_events_pending():
                gtk.gtk_main_iteration()
            time.sleep(.01)
        self.key("Return")

    def read(self):
        gtk.gtk_clipboard_set_text(self.clip, b"", 0)
        self.key("Control_L", "a")
        self.key("Control_L", "c")
        time.sleep(.2)
        selection = ptr(call(gtk, "gtk_clipboard_wait_for_contents", ptr, self.clip, self.atom(b"text/html")))
        if not selection:
            return ""
        try:
            length = c.c_int()
            data = call(gtk, "gtk_selection_data_get_data_with_length", ptr, selection, c.byref(length))
            if not data or not 0 < length.value <= 16 * 1024 * 1024:
                return ""
            return c.string_at(data, length.value).decode("utf-8", "replace")
        finally:
            gtk.gtk_selection_data_free(selection)

    def close(self):
        gtk.gtk_clipboard_set_text(self.clip, b"", 0)
        x.XCloseDisplay(self.display)
