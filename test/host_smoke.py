"""Portable launcher tests. These do NOT prove Android runtime compatibility."""
import os, pathlib, socket, subprocess, tempfile, time, urllib.request, json, shutil, unittest
ROOT=pathlib.Path(__file__).resolve().parents[1]
def free_port():
    with socket.socket() as s:
        s.bind(('127.0.0.1',0))
        return s.getsockname()[1]
def fetch(port):
    with urllib.request.urlopen(f'http://127.0.0.1:{port}', timeout=.3) as r:
        return json.load(r)
def wait_for(port):
    for _ in range(60):
        try: return fetch(port)
        except OSError: time.sleep(.1)
    raise AssertionError('server did not start')
class Smoke(unittest.TestCase):
    def test_independent_processes(self):
        with tempfile.TemporaryDirectory() as d:
            launcher=pathlib.Path(d)/'launcher'
            subprocess.run(['gcc','-Wall','-Wextra','-Werror',str(ROOT/'native/launcher.c'),'-o',str(launcher)],check=True)
            p1,p2=free_port(),free_port()
            while p1==p2:p2=free_port()
            processes=[]
            def start(port,entry):
                p=subprocess.Popen([str(launcher),shutil.which('node'),str(ROOT/entry)],env={**os.environ,'PORT':str(port),'HOST':'127.0.0.1'},stdout=subprocess.DEVNULL)
                processes.append(p)
                return p
            try:
                a=start(p1,'fixtures/basic/server.js')
                b=start(p2,'fixtures/esm/index.mjs')
                self.assertEqual(wait_for(p1)['port'],p1)
                self.assertEqual(wait_for(p2)['port'],p2)
                a.terminate();a.wait(timeout=8)
                with self.assertRaises(OSError):fetch(p1)
                self.assertEqual(fetch(p2)['port'],p2)
                a=start(p1,'fixtures/basic/server.js')
                self.assertEqual(wait_for(p1)['port'],p1)
                self.assertNotEqual(fetch(p1)['pid'],fetch(p2)['pid'])
            finally:
                for p in processes:
                    if p.poll() is None:p.terminate();p.wait(timeout=8)
if __name__=='__main__':unittest.main()
