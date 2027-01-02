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


class FocusLost(RuntimeError):
    """No safe keyboard target. Leave the desktop for operator verification."""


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
            x.XCloseDisplay(self.display)
            raise FocusLost()
        try:
            if not hint.kind or b"chrom" not in c.string_at(hint.kind).lower():
                x.XCloseDisplay(self.display)
                raise FocusLost()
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
            raise FocusLost()
        codes = [x.XKeysymToKeycode(self.display, x.XStringToKeysym(k.encode())) for k in keys]
        for code in codes:
            xt.XTestFakeKeyEvent(self.display, code, 1, 0)
        for code in reversed(codes):
            xt.XTestFakeKeyEvent(self.display, code, 0, 0)
        x.XSync(self.display, 0)
        time.sleep(.08)

    def paste(self, value):
        gtk.gtk_clipboard_set_text(self.clip, value.encode(), -1)
        self.key("Control_L", "v")
        for _ in range(30):
            while gtk.gtk_events_pending():
                gtk.gtk_main_iteration()
            time.sleep(.01)

    def go(self, url):
        self.key("Control_L", "l")
        self.paste(url)
        self.key("Return")

    def find_link(self, label):
        self.key("Escape")
        self.key("Control_L", "Home")
        self.key("Control_L", "f")
        time.sleep(.3)
        self.key("Control_L", "a")
        self.paste(label)
        time.sleep(.2)
        self.key("Escape")
        time.sleep(.25)
        return self.selection()

    def read(self):
        self.key("Control_L", "a")
        return self.selection()

    def selection(self):
        gtk.gtk_clipboard_set_text(self.clip, b"", 0)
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

    def property_value(self, window, name):
        kind, bits, count, rest, data = c.c_ulong(), c.c_int(), c.c_ulong(), c.c_ulong(), ptr()
        x.XGetWindowProperty(self.display, c.c_ulong(window), x.XInternAtom(self.display, name, 0),
                             0, 4096, 0, 0, c.byref(kind), c.byref(bits), c.byref(count),
                             c.byref(rest), c.byref(data))
        if not data:
            return None
        try:
            if bits.value == 32:
                return c.cast(data, c.POINTER(c.c_ulong))[:count.value]
            return c.string_at(data, count.value)
        finally:
            x.XFree(data)

    def save_dialog(self):
        root = call(x, "XDefaultRootWindow", c.c_ulong, self.display)
        active = self.property_value(root, b"_NET_ACTIVE_WINDOW")
        if not active or active == [self.focus]:
            return False
        dialog = active[0]
        if self.property_value(dialog, b"WM_TRANSIENT_FOR") != [self.focus]:
            return False
        title = (self.property_value(dialog, b"_NET_WM_NAME") or b"").decode(errors="replace").lower()
        return (b"chrom" in (self.property_value(dialog, b"WM_CLASS") or b"").lower()
                and x.XInternAtom(self.display, b"_NET_WM_WINDOW_TYPE_DIALOG", 0)
                in (self.property_value(dialog, b"_NET_WM_WINDOW_TYPE") or [])
                and any(word in title for word in ("save", "另存", "保存")))

    def cancel_save(self, child):
        owner = self.focus
        if child <= 1 or child == owner or self.active() != child or not self.save_dialog():
            return False
        try:
            self.focus = child
            self.key("Escape")
        finally:
            self.focus = owner
        for _ in range(10):
            if self.active() == owner:
                return True
            time.sleep(.1)
        return False

    def save_txt(self, destination):
        if not self.save_dialog() or destination.exists():
            raise RuntimeError()
        # The dialog has a separate input focus. Never send keys to the underlying tab.
        owner = self.focus
        child = self.active()
        if child <= 1 or child == owner:
            raise RuntimeError()
        try:
            self.focus = child
            gtk.gtk_clipboard_set_text(self.clip, b"", 0)
            self.key("Control_L", "a")
            self.key("Control_L", "c")
            time.sleep(.2)
            value = call(gtk, "gtk_clipboard_wait_for_text", ptr, self.clip)
            if not value:
                raise RuntimeError()
            try:
                filename = c.string_at(value).decode(errors="replace")
            finally:
                gtk.g_free(ptr(value))
            if not filename.lower().endswith(".txt") or "/" in filename:
                raise RuntimeError()
            self.paste(str(destination))
        finally:
            self.focus = owner
        if not self.save_dialog() or self.active() != child:
            raise RuntimeError()
        try:
            self.focus = child
            self.key("Return")
        finally:
            self.focus = owner
