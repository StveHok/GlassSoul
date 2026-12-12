import os
import sys
from pathlib import Path

frozen = getattr(sys, "frozen", False)
os.chdir(Path(sys.executable if frozen else __file__).resolve().parent)
if "--self-test" in sys.argv:
    try:
        from app.link.packaging_check import check

        check()
    except Exception:
        if sys.stderr is not None:
            import traceback
            traceback.print_exc()
        sys.exit(1)
    sys.exit(0)

try:
    from app.link.desktop import main

    main()
except Exception as e:
    from tkinter import messagebox

    hint = "请完整解压便携包，或重新安装镜灵 PC。" if frozen else "请检查虚拟环境和依赖。"
    messagebox.showerror("镜灵", f"启动失败，{hint}\n{type(e).__name__}")
    sys.exit(1)
