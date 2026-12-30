"""Exercise real watchdog control flow with mocked clock and phone commands.
No adb, phone, settings database, or package manager is accessed.
"""
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT=Path(__file__).with_name("m51_restore_watchdog.sh")
BASH=(r"C:\Program Files\Git\bin\bash.exe" if os.name=="nt" else shutil.which("bash"))

@unittest.skipUnless(BASH and Path(BASH).is_file(),"local POSIX shell unavailable")
class WatchdogTest(unittest.TestCase):
    def run_case(self,mode):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            marker=root/"heartbeat"
            next_marker=root/"heartbeat.next"
            self_file=root/"watchdog.sh"
            clock=root/"clock"
            log=root/"actions"
            marker.write_text("100\n",encoding="utf-8")
            next_marker.write_text("pending",encoding="utf-8")
            clock.write_text("100\n",encoding="utf-8")
            src=SCRIPT.read_text(encoding="utf-8")
            start=src.index("uptime_seconds() {")
            end=src.index("\nstarted=",start)
            STUB=r'''uptime_seconds() { cat "$TEST_CLOCK"; }
steps=0
sleep() {
    steps=$((steps+1))
    now=$((100+steps*60))
    printf '%s\n' "$now" > "$TEST_CLOCK"
    case "$TEST_MODE" in
      invalid)
        case "$steps" in
          1) printf '%s\n' "$now" > "$marker";;
          2) : > "$marker";;
          3) printf '%s\n' "$now" > "$marker";;
          4) rm -f "$marker";;
        esac;;
      absolute) printf '%s\n' "$now" > "$marker";;
      stale) ;;
    esac
    if [ "$steps" -gt 15 ]; then exit 99; fi
}
settings() {
    if [ "$1" = get ]; then
        printf '%s\n' 'com.zfdang.touchhelper.m0/.Service:example.other/.Service'
    else
        printf 'settings %s\n' "$*" >> "$TEST_LOG"
    fi
}
pm() { printf 'pm %s\n' "$*" >> "$TEST_LOG"; }
'''
            self_file.write_text(src[:start]+STUB+src[end:],encoding="utf-8",newline="\n")
            env=dict(os.environ,TEST_MODE=mode,TEST_CLOCK=clock.as_posix(),TEST_LOG=log.as_posix())
            result=subprocess.run([BASH,self_file.as_posix(),marker.as_posix(),self_file.as_posix(),"1","540"],env=env,text=True,capture_output=True,timeout=15)
            self.assertEqual(result.returncode,0,result.stderr)
            self.assertFalse(marker.exists())
            self.assertFalse(next_marker.exists())
            self.assertFalse(self_file.exists())
            return log.read_text(encoding="utf-8") if log.exists() else ""
    def test_transient_invalid_heartbeat_keeps_last_valid(self):
        self.assertEqual(self.run_case("invalid"),"")
    def test_stale_heartbeat_restores_only_lab(self):
        result=self.run_case("stale")
        self.assertIn("example.other/.Service:com.zfdang.touchhelper/com.zfdang.touchhelper.TouchHelperService",result)
        self.assertIn("pm uninstall com.zfdang.touchhelper.m0\n",result)
        self.assertIn("pm uninstall com.zfdang.touchhelper.m0fixture\n",result)
        self.assertNotIn("pm uninstall com.zfdang.touchhelper\n",result)
    def test_absolute_cap_even_with_fresh_heartbeat(self):
        self.assertIn("pm uninstall com.zfdang.touchhelper.m0fixture",self.run_case("absolute"))

if __name__=="__main__":unittest.main()
