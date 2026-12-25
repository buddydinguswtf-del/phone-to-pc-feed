import subprocess, sys, os
here = os.path.dirname(os.path.abspath(__file__))
subprocess.Popen([sys.executable.replace("python.exe", "pythonw.exe"),
                  os.path.join(here, "phone_feed_server.py")],
                 cwd=here, creationflags=0x08000000)
