"""Offline packaging smoke check. Never open the real user's pairing store."""

from pathlib import Path
from tempfile import TemporaryDirectory


def check():
    import tkinter as tk

    import iroh
    import segno
    from PIL import Image
    from docx import Document
    from pypdf import PdfReader
    from app.services.sync import SyncCoordinator
    from .desktop import Desktop

    with TemporaryDirectory(prefix="glasssoul-check-") as temp:
        with Image.open(Path(__file__).with_name("companion.webp")) as image:
            image.load()
        Document().add_paragraph("镜灵")
        root = tk.Tk()
        root.withdraw()
        panel = Desktop(root, Path(temp) / "Link")
        try:
            panel.hub.ports["lan"] = 0
            link = panel.wait(panel.ensure("lan")).result(12)
            # No invitation is issued. Check that the native DLL and QR encoder work.
            ticket = iroh.EndpointTicket.from_addr(link.ep.addr())
            segno.make(str(ticket))
            root.update_idletasks()
        finally:
            panel.quit()
