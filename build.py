#!/usr/bin/env python3
import subprocess,sys,shutil,os,zipfile,hashlib
from pathlib import Path
ROOT=Path(__file__).resolve().parent;TC=ROOT.parent/".toolchain";JDK=TC/"jdk-17.0.21.1+2"/"bin";SDK=TC/"sdk";BT=SDK/"build-tools/36.0.0";AJ=SDK/"platforms/android-36/android.jar"
def run(a):
 print("+"," ".join(map(str,a)),flush=True);env=dict(os.environ);env["JAVA_HOME"]=str(JDK.parent);env["PATH"]=str(JDK)+os.pathsep+env.get("PATH","")
 p=subprocess.run([str(x) for x in a],capture_output=True,text=True,env=env)
 if p.stdout.strip():print(p.stdout.strip()[:3000])
 if p.returncode:print(p.stderr.strip()[:8000]);sys.exit(p.returncode)
 return p
app=ROOT/"app";build=ROOT/"build"
if build.exists():shutil.rmtree(build)
(build/"classes").mkdir(parents=True);(build/"dex").mkdir()
run([BT/"aapt2","compile","--dir",app/"src/main/res","-o",build/"res.zip"])
run([BT/"aapt2","link","-o",build/"unsigned.apk","-I",AJ,build/"res.zip","--manifest",app/"src/main/AndroidManifest.xml","--min-sdk-version","26","--target-sdk-version","36","--version-code","1","--version-name","1.0"])
src=list((app/"src/main/java").rglob("*.java"))
run([JDK/"javac","-encoding","UTF-8","-source","17","-target","17","-cp",AJ,"-d",build/"classes"]+src)
classes=list((build/"classes").rglob("*.class"));print("classes",len(classes))
run([BT/"d8","--lib",AJ,"--min-api","26","--output",build/"dex"]+classes)
with zipfile.ZipFile(build/"unsigned.apk","a",zipfile.ZIP_DEFLATED) as z:
 for d in sorted((build/"dex").glob("*.dex")):z.write(d,d.name)
ks=ROOT/"debug.keystore"
if not ks.exists():run([JDK/"keytool","-genkeypair","-keystore",ks,"-storepass","android","-keypass","android","-alias","androiddebugkey","-keyalg","RSA","-keysize","2048","-validity","10000","-dname","CN=Android Debug,O=Android,C=US"])
run([BT/"zipalign","-f","-p","4",build/"unsigned.apk",build/"aligned.apk"])
out=ROOT/"phonefeed-v1.0.apk"
run([BT/"apksigner","sign","--ks",ks,"--ks-pass","pass:android","--key-pass","pass:android","--out",out,build/"aligned.apk"])
run([BT/"apksigner","verify","--print-certs",out])
p=run([BT/"aapt","dump","badging",out]);print("\n".join(p.stdout.splitlines()[:5]))
p2=run([BT/"aapt","dump","permissions",out]);print("PERMISSIONS:",p2.stdout.strip() or "(none)")
h=hashlib.sha256(out.read_bytes()).hexdigest();print("APK OK",out,out.stat().st_size,h)
(ROOT/"SHA256.txt").write_text(f"{h}  {out.name}  {out.stat().st_size} bytes\n")
