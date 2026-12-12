import os
import sys
from pathlib import Path

os.chdir(Path(__file__).resolve().parent)
try:
    from app.link.desktop import main

    main()
except Exception as e:
    from tkinter import messagebox

    messagebox.showerror(
        "镜灵", f"启动失败，请检查虚拟环境和依赖。\n{type(e).__name__}: {str(e)[:200]}"
    )
