#!/usr/bin/env python3
"""Verify normal vs experimental APK contents and native 16KiB alignment, no device."""
import argparse
import hashlib
import json
import subprocess
import tempfile
import zipfile
from pathlib import Path

def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest()
def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--apk-root",required=True,type=Path)
    p.add_argument("--zipalign",required=True)
    p.add_argument("--readelf",required=True)
    p.add_argument("--dexdump",required=True)
    p.add_argument("--output",required=True,type=Path)
    a=p.parse_args()
    expected={"lib/arm64-v8a/libtouchhelper_jni.so","lib/x86_64/libtouchhelper_jni.so"}
    rows=[]
    for mode in ("normal","lab"):
        files=sorted((a.apk_root/mode).glob("*.apk"))
        if len(files)!=2:raise RuntimeError("Expected debug and release APKs for "+mode)
        for apk in files:
            with zipfile.ZipFile(apk) as z:
                libs={n for n in z.namelist() if n.startswith("lib/") and n.endswith(".so")}
                assert libs==(expected if mode=="lab" else set()),(mode,libs)
                detail=[]
                with tempfile.TemporaryDirectory(prefix="m3-verify-") as tmp:
                    for name in sorted(libs):
                        dest=Path(tmp)/"lib.so";dest.write_bytes(z.read(name))
                        header=subprocess.check_output([a.readelf,"-h",str(dest)],text=True)
                        assert ("AArch64" if "arm64" in name else "Advanced Micro Devices X86-64") in header
                        segments=subprocess.check_output([a.readelf,"-lW",str(dest)],text=True)
                        align=[int(line.split()[-1],16) for line in segments.splitlines() if line.strip().startswith("LOAD ")]
                        assert align and min(align)>=16384
                        syms=subprocess.check_output([a.readelf,"--dyn-syms","--wide",str(dest)],text=True)
                        for method in ("nativeAbi","nativeCreate","nativeEvaluate","nativeClose","nativeSession"):
                            assert f"Java_com_zfdang_touchhelper_RustNativeBridge_{method}" in syms
                        detail.append({"abi":name.split("/")[1],"bytes":dest.stat().st_size,"sha256":sha(dest),"load_align_min":min(align),
                                       "storage":"stored" if z.getinfo(name).compress_type==zipfile.ZIP_STORED else "compressed"})
                    dex_present=False
                    if mode=="lab":
                        # R8/native declarations must preserve the exact class and five JNI method names.
                        for name in z.namelist():
                            if not name.startswith("classes") or not name.endswith(".dex"):continue
                            dest=Path(tmp)/"classes.dex";dest.write_bytes(z.read(name))
                            with (Path(tmp)/"dump.txt").open("w",encoding="utf-8") as f:
                                subprocess.run([a.dexdump,str(dest)],stdout=f,stderr=subprocess.DEVNULL,check=True)
                            data=(Path(tmp)/"dump.txt").read_text(encoding="utf-8",errors="replace")
                            marker="Lcom/zfdang/touchhelper/RustNativeBridge;"
                            for section in data.split("Class #"):
                                if "Class descriptor" in section and marker in section.split("Access flags",1)[0]:
                                    if all(f"'{method}'" in section for method in ("nativeAbi","nativeCreate","nativeEvaluate","nativeClose","nativeSession")):
                                        dex_present=True;break
                            if dex_present:break
                        assert dex_present,"JNI class/methods not kept in APK"
            subprocess.run([a.zipalign,"-c","-P","16","4",str(apk)],capture_output=True,check=True)
            rows.append({"mode":mode,"apk":apk.name,"bytes":apk.stat().st_size,"sha256":sha(apk),
                         "native":detail,"dex_native_names_present":dex_present if mode=="lab" else None,"zipalign_16k_pass":True})
    a.output.parent.mkdir(parents=True,exist_ok=True)
    a.output.write_text(json.dumps(rows,indent=2)+"\n",encoding="utf-8")
    print(json.dumps(rows,indent=2))
if __name__=="__main__":main()
