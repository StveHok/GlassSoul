"""Single owner for the per-user pairing store and its two UDP listeners on Windows."""

import ctypes
from ctypes import wintypes
from contextlib import contextmanager
import hashlib
import os

_kernel = ctypes.WinDLL("kernel32", use_last_error=True)
_create = _kernel.CreateEventW
_create.argtypes = (wintypes.LPVOID, wintypes.BOOL, wintypes.BOOL, wintypes.LPCWSTR)
_create.restype = wintypes.HANDLE
_set = _kernel.SetEvent
_set.argtypes = (wintypes.HANDLE,)
_set.restype = wintypes.BOOL
_wait = _kernel.WaitForSingleObject
_wait.argtypes = (wintypes.HANDLE, wintypes.DWORD)
_wait.restype = wintypes.DWORD
_close = _kernel.CloseHandle
_close.argtypes = (wintypes.HANDLE,)
_close.restype = wintypes.BOOL
ERROR_ALREADY_EXISTS = 183


@contextmanager
def single_client(base, *, activate=True):
    """Yield a nonblocking wake check to the first process, None to subsequent ones."""
    path = os.path.normcase(os.path.realpath(base))
    name = "Local\\GlassSoul.Link." + hashlib.sha256(os.fsencode(path)).hexdigest()
    ctypes.set_last_error(0)
    event = _create(None, False, False, name)
    error = ctypes.get_last_error()
    if not event:
        raise ctypes.WinError(error)
    try:
        if error == ERROR_ALREADY_EXISTS:
            if activate and not _set(event):
                raise ctypes.WinError(ctypes.get_last_error())
            yield None
        else:
            yield lambda: _wait(event, 0) == 0
    finally:
        _close(event)
