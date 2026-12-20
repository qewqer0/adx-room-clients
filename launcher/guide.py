"""Local installer for ADX and MajdataPlay. Start with START.cmd on Windows x64."""
import concurrent.futures
import contextlib
import ctypes
import datetime as dt
import hashlib
import ipaddress
import json
import os
import re
from pathlib import Path
import secrets
import shutil
import socket
import ssl
import subprocess as sp
import sys
import threading
import time
import traceback
import urllib.request
from urllib.parse import urlsplit
import webbrowser
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

APP = Path(__file__).resolve().parent
sys.path.insert(0,str(APP))
SKILL = APP.parent / "skills/build-adx-room"
if len(sys.argv) != 5:
    raise SystemExit("请从开局包根目录启动 START.cmd")
ROOT = Path(sys.argv[1]).resolve()
REV, SERVER_REV, MODE = sys.argv[2:]
if any(not re.fullmatch("[a-f0-9]{40}", ref) for ref in (REV, SERVER_REV)):
    raise ValueError("Invalid source identity")
CHANNEL = json.loads((APP/"channel.json").read_text("utf8"))
if SERVER_REV != CHANNEL["server"]:
    raise RuntimeError("Unexpected server revision")
ORIGIN_LABEL = {"github":"GitHub 已同步","cache":"离线 · 上次校验的缓存",
                "bundled":"固定随包版","offline":"离线 · 随包源码"}[MODE]


def version_info():
    # Derive display and cache versions from the actual packers, with no duplicated release number.
    recipe = (SKILL/"assets/adx/repack.py").read_text("utf8")
    script = (SKILL/"scripts/build.py").read_text("utf8")
    versions = {}
    for key, line in (("adx", next(x for x in recipe.splitlines() if '("manifest", "versionName"):' in x)),
                      ("maj", next(x for x in script.splitlines() if x.startswith("MAJ_VERSION = ")))):
        version = line.split('"')[-2]
        if not re.fullmatch(r"[0-9][0-9A-Za-z.-]{1,45}",version):
            raise ValueError("Unexpected Android version")
        versions[key] = version
    return versions


VERSIONS = version_info()

import originals
import majfiles
import majupm
import majgradle
RUN = ROOT / "run"
SRC = RUN / ("server-" + SERVER_REV[:12])
TOOLS = RUN / "tools"
CACHE = RUN / "cache"
OUT = ROOT / "output"
PY = RUN / "py" / "python.exe"
LOG = RUN / "build.log"
PORT = 8780
DEPS = json.loads((APP / "downloads.json").read_text("utf8"))
EXTRA = []
for i, dependency in enumerate(json.loads((SKILL/"assets/adx/dependencies.json").read_text("utf8"))):
    EXTRA.append("addon"+str(i))
    DEPS[EXTRA[-1]] = (dependency["url"], dependency["sha256"])
APK_SHA = "314447d1196fc661b295bca428259239241782776db6e44668c3e6d3f036a6e9"
PRIVATE = [ipaddress.ip_network(x) for x in ("192.168.0.0/16","10.0.0.0/8","172.16.0.0/12")]
TASK = dict(phase="waiting", progress=0, detail="等待开始", code="", changed=False)
LAN = {}
BLANK = "https://rooms.example.org"
UNITY = "6000.3.17f1"
LOCK = threading.RLock()
STOP = threading.Event()
CHILDREN = []
TOKEN = secrets.token_urlsafe(24)


class Problem(Exception):
    pass


def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def inputs():
    return [f for f in (ROOT / "input").glob("*.apk") if f.is_file()]


def addresses():
    # Use only interfaces on this PC, never a public listener or wildcard.
    found = []
    for _, _, _, _, pair in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET, socket.SOCK_STREAM):
        ip = ipaddress.ip_address(pair[0])
        if any(ip in net for net in PRIVATE) and str(ip) not in found:
            found.append(str(ip))
    return sorted(found, key=lambda s: not s.startswith("192.168."))


def network_kinds(ips):
    # Return just the interface type. Avoid leaking computer, connection or adapter names.
    if os.name != "nt" or not ips:
        return {}
    try:
        ps = Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
        query = ("[Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces() | "
                 "ForEach-Object { $kind=$_.NetworkInterfaceType.ToString(); "
                 "$_.GetIPProperties().UnicastAddresses | ForEach-Object { "
                 "if($_.Address.AddressFamily -eq 'InterNetwork') { "
                 "Write-Output ($_.Address.ToString()+' '+$kind) } } }")
        result=sp.run([ps,"-NoProfile","-NonInteractive","-Command",query],
                      creationflags=sp.CREATE_NO_WINDOW,capture_output=True,timeout=6)
        pairs=[line.split() for line in result.stdout.decode("ascii","ignore").splitlines()]
        return {p[0]: "Wi-Fi" for p in pairs if len(p)==2 and p[0] in ips and p[1]=="Wireless80211"}
    except (OSError,sp.SubprocessError):
        return {}


def status(phase, progress, detail, **more):
    with LOCK:
        TASK.update(phase=phase, progress=progress, detail=detail, **more)
    print(f"[{progress}%] {detail}", flush=True)


def execute(args, cwd, env=None, *, start=False, limit=480, watch=None):
    if STOP.is_set():
        raise Problem("已停止")
    with LOG.open("ab") as log:
        child = sp.Popen([str(a) for a in args], cwd=cwd, env=env, stdout=log, stderr=sp.STDOUT,
                         creationflags=sp.CREATE_NO_WINDOW)
    CHILDREN.append(child)
    if start:
        return child
    try:
        if watch is not None:
            end=time.monotonic()+limit
            while child.poll() is None:
                left=end-time.monotonic()
                if left<=0:raise sp.TimeoutExpired(args,limit)
                try:child.wait(timeout=min(4,left))
                except sp.TimeoutExpired:
                    watch()
                    if STOP.is_set():
                        child.terminate()
                        raise Problem("已停止")
        if child.wait(timeout=limit):
            raise Problem("操作未完成，请按当前步骤检查依赖和网络。")
    except sp.TimeoutExpired:
        child.kill()
        raise Problem("等待超时，请检查网络后重试。")


def fetch(name):
    url, check = DEPS[name]
    file = CACHE / url.rsplit("/", 1)[-1]
    partial = file.with_name(file.name + ".part")
    if not file.is_file() or sha(file) != check:
        curl = Path(os.environ["SystemRoot"]) / "System32" / "curl.exe"
        args = [curl, "--proto", "=https", "--proto-redir", "=https", "-fLsS",
                "--retry", "2", "--connect-timeout", "25", "--max-time", "2400",
                "--output", partial, url]
        try:
            execute(args, ROOT, limit=7500)
        except Problem as e:
            raise Problem(f"{file.name} 下载失败。检查网络，或按 README.txt 放入缓存。") from e
        if sha(partial) != check:
            raise Problem(f"{file.name} 校验不符，已停止。请重新下载官方文件。")
        partial.replace(file)
    return file


def unpack(name):
    src = fetch(name)
    if name == "nv" or name in EXTRA:
        return src
    dest = TOOLS / name
    marker = dest / ".verified"
    if not marker.is_file() or marker.read_text().strip() != DEPS[name][1]:
        dest.mkdir(parents=True,exist_ok=True)
        with zipfile.ZipFile(src) as z:
            for item in z.infolist():
                if STOP.is_set():
                    raise Problem("已停止")
                if not (dest / item.filename).resolve().is_relative_to(dest.resolve()):
                    raise Problem("压缩包路径异常。")
                z.extract(item, dest)
        marker.write_text(DEPS[name][1])
    return dest


def toolchain(client,lan):
    for d in [OUT, TOOLS, CACHE, RUN / "tmp", RUN / "state"]:
        d.mkdir(parents=True,exist_ok=True)
    names = ["node"] if lan else []
    if lan or client:
        names += ["crypto","cffi","pycparser"]
    if client:
        names += ["jdk","nv","platform","buildtools","ndk"] + EXTRA
    with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
        jobs = {pool.submit(unpack, n):n for n in names}
        for i, job in enumerate(concurrent.futures.as_completed(jobs), 1):
            job.result()
            status("tools", 20+int(20*i/len(names)),f"工具就绪  {i} / {len(names)}    ·    {jobs[job]}")
    pythonpath = PY.parent / "python312._pth"
    pythonpath.write_text("python312.zip\n.\n../tools/crypto\n../tools/cffi\n../tools/pycparser\n", encoding="ascii")
    for name in ["crypto","cffi","pycparser"]:
        if str(TOOLS / name) not in sys.path:
            sys.path.append(str(TOOLS / name))
    node = TOOLS / "node/node-v24.24.0-win-x64"
    env = {k:v for k,v in os.environ.items() if not k.upper().startswith(("ADX_", "NODE_", "NPM_CONFIG_", "PYTHON", "JAVA_"))}
    env.update(PATH=str(node)+os.pathsep+os.environ["PATH"], TEMP=str(RUN / "tmp"), TMP=str(RUN / "tmp"),
               npm_config_cache=str(RUN / "npm"), npm_config_audit="false", npm_config_fund="false")
    return node,env


def certificate(ip):
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import rsa
    directory = RUN / "tls" / ip
    directory.mkdir(parents=True,exist_ok=True)
    keyfile,certfile = directory / "server.key", directory / "server.crt"
    now = dt.datetime.now(dt.timezone.utc)
    cert = None
    if keyfile.is_file() and certfile.is_file():
        cert = x509.load_pem_x509_certificate(certfile.read_bytes())
    if cert is None or cert.not_valid_after_utc <= now + dt.timedelta(days=2):
        key = rsa.generate_private_key(public_exponent=65537,key_size=2048)
        dn = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, ip)])
        cert = (x509.CertificateBuilder().subject_name(dn).issuer_name(dn).public_key(key.public_key())
                .serial_number(x509.random_serial_number()).not_valid_before(now-dt.timedelta(days=1))
                .not_valid_after(now+dt.timedelta(days=365)).add_extension(x509.BasicConstraints(ca=True,path_length=0),critical=True)
                .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ipaddress.ip_address(ip))]),critical=False)
                .sign(key, hashes.SHA256()))
        keyfile.write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                              serialization.NoEncryption()))
        certfile.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    return keyfile,certfile,cert.fingerprint(hashes.SHA256()).hex()


def server(node,env,ip,origin,key,cert):
    cache = SRC / ".launcher-build.sha"
    # Rebuild only if the public source or pinned toolchain changed.
    files = sorted(list((SRC / "src").glob("*.ts")) + [SRC / x for x in
                   ("library-fingerprint.mjs","package.json","package-lock.json","tsconfig.json")])
    digest = hashlib.sha256((SERVER_REV+"".join(sha(p) for p in files)+DEPS["node"][1]).encode()).hexdigest()
    if (not cache.is_file() or cache.read_text() != digest or not (SRC / "worker.mjs").is_file()
            or not (SRC / "node_modules/miniflare").is_dir() or not (SRC / "browser-fingerprint.mjs").is_file()):
        status("server",45,"正在安装公开服务端的依赖")
        npm = [node / "node.exe",node / "node_modules/npm/bin/npm-cli.js"]
        execute(npm+["ci","--ignore-scripts","--prefer-offline","--include=dev","--no-fund","--no-audit"],SRC,env,limit=1200)
        status("server",54,"检查并构建房间服务")
        for task in ("check", "build"):
            execute(npm+["run",task],SRC,env)
        cache.write_text(digest, encoding="ascii")
    # No long-term library is required for guests. Never connect to a pre-existing local catalog.
    private = dict(env, ADX_HOST=ip, ADX_PORT=str(PORT), ADX_STATE=str(RUN / "state"), ADX_PUBLIC_ORIGIN=origin,
                   ADX_PC_LIBRARY_PORT="0", ADX_SERVER_LIBRARY_PORT="0", ADX_TLS_CERT=str(cert), ADX_TLS_KEY=str(key))
    state = execute([node / "node.exe","gateway.mjs"],SRC,private,start=True)
    context = ssl.create_default_context(cafile=str(cert))
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}),urllib.request.HTTPSHandler(context=context))
    for _ in range(100):
        if state.poll() is not None:
            raise Problem("房间服务已退出，检查端口、电脑运行库或本机防火墙。")
        try:
            with opener.open(origin+"/api/health",timeout=2) as resp:
                if json.load(resp)["ok"]:
                    break
        except OSError:
            pass
        time.sleep(.3)
    else:
        raise Problem("房间启动超时，请检查所选网络。")
    status("server",62,"正在模拟两人进房，检查加密连接")
    execute([node / "node.exe","deploy/verify.mjs",origin], SRC, dict(env,NODE_EXTRA_CA_CERTS=str(cert)),limit=70)
    return state


def preset(text):
    text=text.strip().rstrip("/")
    if not text:return BLANK
    if not re.fullmatch(r"https://[a-zA-Z0-9.-]+(?::[0-9]{1,5})?",text):
        raise Problem("请填完整的 https:// 地址，不带路径、用户名、密码或参数。也可先留空。")
    parsed=urlsplit(text)
    try:port=parsed.port
    except ValueError:raise Problem("服务端口应为 1 到 65535。")
    if port==0:raise Problem("无效端口。")
    host=parsed.hostname
    if len(host)>253 or host.endswith("."):
        raise Problem("请检查主机名。")
    if re.fullmatch('[0-9.]+',host):
        try:ip=ipaddress.IPv4Address(host)
        except ValueError:raise Problem("公网 IPv4 格式不正确。")
        if not ip.is_global or ip.is_multicast:
            raise Problem("公网模式请用受信的公网地址。本机开服请选局域网。")
    else:
        if "." not in host or any(not re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?",x) for x in host.split(".")):
            raise Problem("请填写公网域名。中文域名请先转为 ASCII。")
        if host.endswith((".local",".localhost",".internal",".example",".invalid",".test")) or host in ("example.org","rooms.example.org","example.com"):
            raise Problem("示例域名不能用来开房。暂时没有地址请留空，在手机里填写。")
    return "https://"+host+(":"+str(port) if port and port!=443 else "")


def unity_paths():
    candidates=[]
    for v in ("UNITY_EDITOR_PATH","UNITY_EDITOR","UNITY_HOME"):
        if os.environ.get(v):candidates.append(Path(os.environ[v].strip('"')))
    for v in ("ProgramFiles","ProgramW6432"):
        if os.environ.get(v):candidates.append(Path(os.environ[v])/"Unity"/"Hub"/"Editor"/UNITY/"Editor/Unity.exe")
    home=Path(os.environ.get("APPDATA",Path.home()))/"UnityHub"
    for filename in ("editors.json","editors-v2.json","secondaryInstallPath.json"):
        try:
            raw=json.loads((home/filename).read_text("utf-8-sig"))
            def paths(x):
                if isinstance(x,dict):
                    for item in x.values():yield from paths(item)
                elif isinstance(x,list):
                    for item in x:yield from paths(item)
                elif isinstance(x,str) and Path(x).is_absolute() and not x.startswith(("\\\\","//")):
                    if x.lower().endswith("unity.exe") and UNITY in x:yield Path(x)
                    if filename=="secondaryInstallPath.json":yield Path(x)/UNITY/"Editor/Unity.exe"
            candidates.extend(paths(raw))
        except (ValueError,OSError):pass
    for drive in "CDEFGH":
        for prefix in ("Unity","Unity Data","Unity/Hub/Editor","Program Files/Unity/Hub/Editor"):
            candidates.append(Path(drive+":/")/prefix/UNITY/"Editor/Unity.exe")
    for p in candidates:
        try:
            if p.name.lower()!="unity.exe":p=p/"Editor/Unity.exe"
            if p.is_file() and (p.parent/"Data/PlaybackEngines/AndroidPlayer").is_dir():
                yield p.resolve()
        except OSError:pass


def editor(value):
    value=value.strip().strip('"')
    if not value:
        found=next(unity_paths(),None)
        if not found:raise Problem("请先通过 Unity Hub 安装 6000.3.17f1 与 Android 模块，或输入 Unity.exe 的完整路径。")
        value=str(found)
    if not re.match(r"^[A-Za-z]:[\\/]",value) or any(c in value for c in ['"',"\n","\r","\0"]):
        raise Problem("请使用本机 Unity.exe 的完整路径。")
    p=Path(value).resolve()
    if p.name.lower()!="unity.exe" or not p.is_file():raise Problem("找不到 Unity.exe，请检查安装路径。")
    android=p.parent/"Data/PlaybackEngines/AndroidPlayer"
    if not all((android/x).exists() for x in ("SDK","NDK","OpenJDK/bin/java.exe")):
        raise Problem("在 Unity Hub 为该版本添加 Android Build Support、SDK & NDK Tools 和 OpenJDK。")
    return p


def targets(client,lan,origin):
    title="ADX" if client=="adx" else "MajdataPlay"
    suffix = "" if origin == BLANK else "-" + hashlib.sha256(origin.encode("ascii")).hexdigest()[:8]
    title += ("-LAN-" if lan else "-Online-") + VERSIONS[client] + "-" + REV[:10] + suffix
    return OUT/(title+".apk"), RUN/(title+".json")


def find_adx():
    files=inputs()
    if files:
        if len(files)!=1 or sha(files[0])!=APK_SHA:
            raise Problem("input 里有其他或错误版本的 APK。请移出，或只保留 AstroDX 2.2.0.0023 原版。")
        status("source",19,"已校验 input 中的原版 APK")
        return files[0]
    status("source",3,"正在连接 AstroDX 官方发布页")
    def progress(n,total):
        status("source",3+int(16*n/total),"获取 ADX 原版  ·  %.1f / %.1f MB"%(n/1e6,total/1e6))
    return originals.github_asset("adx",CACHE,progress,STOP.is_set)


def find_maj():
    local=ROOT/"input"/"Maj-source.zip"
    if local.is_file():
        status("source",6,"核对本地 Maj 固定版本及子模块")
        if sha(local)!=originals.MAJ_ZIP_SHA:raise Problem("input/Maj-source.zip 与配套版本不一致。移出后即可使用官方下载。")
        source=local
    else:
        def progress(i,repo,n):
            detail="文件校验中" if n<0 else ("连接中" if n==0 else "%.1f MB"%(n/1e6))
            current=3+(min(8,int(max(n,0)/61500000)) if not i else 10+i)
            status("source",current,f"获取 Maj 源码  {i+1}/6  ·  {repo}  ·  {detail}")
        source=majfiles.get_trees(CACHE/"maj",progress,STOP.is_set)
    status("source",18,"获取 Unity 工程锁定的 Git 依赖")
    majupm.get_packages(CACHE/"maj-upm",lambda i:status("source",18+i//3,f"已校验 Unity Git 依赖  {i}/5"),STOP.is_set)
    return source


def git_for_maj(env):
    exe=shutil.which("git.exe",path=env["PATH"])
    if exe and not Path(exe).resolve().is_relative_to(ROOT):
        return
    status("tools",29,"安装便携 Git，仅用于本次构建")
    src=originals.github_asset("mingit",CACHE,lambda n,t:status("tools",29+int(10*n/t),f"获取便携 Git   {int(n*100/t)}%"),STOP.is_set)
    base=TOOLS/"git"
    mark=base/".verified"
    if not mark.is_file() or mark.read_text("utf8")!=originals.RELEASES["mingit"][-1]:
        base.mkdir(exist_ok=True)
        with zipfile.ZipFile(src) as z:
            for it in z.infolist():
                if STOP.is_set():raise Problem("已停止")
                if not (base/it.filename).resolve().is_relative_to(base.resolve()):raise Problem("Git 压缩包路径异常。")
                z.extract(it,base)
        mark.write_text(originals.RELEASES["mingit"][-1],"utf8")
    if not (base/"cmd/git.exe").is_file():raise Problem("便携 Git 未能解压，请安装 Git for Windows。")
    env["PATH"]=str(base/"cmd")+os.pathsep+env["PATH"]


def work_key(client,origin):
    return hashlib.sha256((client+REV+origin).encode("utf8")).hexdigest()[:12]


def reserve_mb(client,origin,lan,build):
    if not build:return 500 if not lan or alive() else 2000
    if client=="adx":return 6000
    # The first full IL2CPP run takes about 19 GiB here. Requiring another
    # full project's worth of free space on a retry would block resumption.
    work=RUN/("m"+work_key(client,origin))
    if not (work/".prepared").is_file():return 20480
    existing=0
    for base,folders,files in os.walk(work,followlinks=False):
        for file in files:
            with contextlib.suppress(OSError):
                existing+=os.stat(os.path.join(base,file),follow_symlinks=False).st_size
    return max(6000,20480-existing//(1024**2))


def unity_watch(work):
    start=time.time()
    def update():
        log=work/"unity.log"
        try:
            if log.stat().st_mtime<start:return
            with log.open("rb") as stream:
                stream.seek(max(0,log.stat().st_size-131072))
                tail=stream.read()
        except OSError:return
        for marker,pct,label in [
            (b"Build succeeded!",96,"Android 打包完成，正在验签"),
            (b"Building Gradle project",89,"Gradle 正在打包 APK"),
            (b"Building Gradle",88,"正在生成 Android 工程"),
            (b"il2cpp",84,"正在编译安卓端代码"),
            (b"Importing",80,"Unity 正在导入资源")]:
            if marker in tail and TASK["progress"]<pct:
                status("client",pct,label+"  ·  日志见 run/"+work.name+"/unity.log")
                return
    return update


def build_apk(client,source,origin,pin,env,unity,target,stamp):
    temp=SKILL
    key=work_key(client,origin)
    resume=False
    if client=="maj":
        work=RUN/("m"+key)
        ready=work/".prepared"
        if work.exists() and not ready.exists():
            # Do not write over a partial Unity project or user files.
            work=RUN/("m"+secrets.token_hex(4))
            ready=work/".prepared"
        resume=ready.is_file()
    else:work=RUN/("a"+secrets.token_hex(3))
    args=[PY,"-X","utf8","-B",temp/"scripts/build.py",client,"--source",source,"--work",work,"--server",origin]
    if client=="adx":
        jdk=TOOLS/"jdk/zulu17.70.201-ca-jdk17.0.21.1-win_x64"
        args.extend(["--jdk",jdk,"--tools",TOOLS/"buildtools/android-16","--ndk",TOOLS/"ndk/android-ndk-r30",
                    "--platform",TOOLS/"platform/android-36-ext19/android.jar","--jar",fetch("nv"),
                    "--dependencies",CACHE,"--identity",RUN/"identity"])
        if pin:args.extend(["--lan-pin",pin])
        status("client",76,"生成、对齐并验签 ADX 安装包")
        execute(args,temp,env,limit=1200)
        result=work/"ADX-LAN.apk"
    else:
        args.extend(["--portable-cache",CACHE])
        env.update(GIT_TERMINAL_PROMPT="0",GIT_LFS_SKIP_SMUDGE="1",GRADLE_USER_HOME=str(RUN/"gradle"),
                   UPM_CACHE_ROOT=str(RUN/"upm"),DOTNET_CLI_HOME=str(RUN/"dotnet"))
        if not resume:
            status("client",70,"逐项校验 Maj 原版，应用联机补丁")
            execute(args+["--prepare-only"],temp,env,limit=1200)
            ready.write_text(origin,"utf8")
        elif ready.read_text("utf8")!=origin:raise Problem("Maj 缓存与本次配置不同，请重新解压。")
        def progress(i,count,done,total):
            status("client",71+int(6*i/count),f"核对 Android 依赖  {i}/{count}  ·  {done/1e6:.1f} / {total/1e6:.1f} MB")
        majgradle.prepare(RUN,progress,STOP.is_set)
        status("client",78,"Unity 导入并构建 Android ARM64，首次可能较久。详见 run/"+work.name+"/unity.log")
        result=work/"MajdataPlay-LAN.apk"
        try:
            execute(args+["--unity",unity,"--resume"],temp,env,limit=7200,watch=unity_watch(work))
        except Problem:
            gradle=work/"MajdataPlay/Library/Bee/Android/Prj/IL2CPP/Gradle"
            lib=gradle/"unityLibrary/src/main/jniLibs/arm64-v8a/libil2cpp.so"
            if STOP.is_set() or not lib.is_file() or result.exists():
                raise Problem("Unity 未完成。核对版本、许可证、Android 模块和网络。查看 run/"+work.name+"/unity.log、upm.log 或 run/build.log，重试可复用工程。") from None
            status("client",91,"Unity 已导出工程，尝试用本机已缓存的 Gradle 依赖打包")
            execute([PY,"-X","utf8","-B",temp/"scripts/finish_maj_offline.py","--work",work,"--unity",unity],temp,env,limit=1800)
            result=work/"MajdataPlay-LAN-offline.apk"
    if not result.is_file() or b"Verified " not in LOG.read_bytes() or target.exists():
        raise Problem("未能确认 APK 验签结果，或 output 已有同名文件。")
    digest=sha(result)
    if digest.encode("ascii") not in LOG.read_bytes():raise Problem("签名工具返回的安装包摘要不一致。")
    with result.open("rb") as src,target.open("xb") as out:shutil.copyfileobj(src,out)
    if sha(target)!=digest:raise Problem("复制 APK 后校验失败，请检查磁盘。")
    record=dict(client=client,version=VERSIONS[client],commit=REV,serverCommit=SERVER_REV,
                address=origin,fingerprint=pin,sha=digest)
    stamp.write_text(json.dumps(record),"utf8")
    public=dict(apk=target.name,version=VERSIONS[client],sha256=digest,sourceCommit=REV,serverCommit=SERVER_REV,
                source="https://github.com/qewqer0/adx-room-clients/tree/"+REV)
    (target.with_suffix(".build.json")).write_text(json.dumps(public,indent=2)+"\n","utf8")


def terminate():
    for process in reversed(CHILDREN):
        if process.poll() is None:
            with contextlib.suppress(OSError):process.terminate()
    CHILDREN.clear()
    LAN.clear()


def alive():
    return bool(LAN and LAN["process"].poll() is None)


def run(options):
    try:
        client=options["client"]
        lan=options["mode"]=="lan"
        ip=options["ip"]
        status("check",1,"检查配置、缓存及可用空间",code="",changed=False,filename="",client=client,mode=options["mode"],origin="",digest="",cached=False)
        if len(str(ROOT))>56 or " " in str(ROOT):
            raise Problem("请解压到不含空格的短路径，例如 D:\\ADX。")
        if client=="maj" and not str(ROOT).isascii():
            raise Problem("Unity 的安卓构建不支持中文路径。请把整个开局包解压到 D:\\ADX 等英文短路径，再双击 START.cmd。")
        if lan:
            if ip not in addresses():raise Problem("请选择本机的局域网地址。")
            if alive() and LAN["ip"]!=ip:raise Problem("已有局域网服务在运行。要切换网卡，请退出后重新启动。")
            if not alive():
                with socket.socket() as check:
                    try:check.bind((ip,PORT))
                    except OSError:raise Problem("8780 端口繁忙，请检查是否重复启动。")
        origin=f"https://{ip}:{PORT}" if lan else preset(options["address"])
        target,stamp=targets(client,lan,origin)
        build=not (stamp.is_file() and target.is_file())
        if build and target.exists():raise Problem("output 中有同名安装包，请先移出保管。")
        if not build:
            saved=json.loads(stamp.read_text("utf8"))
            if (saved.get("commit")!=REV or saved.get("version")!=VERSIONS[client] or
                    saved.get("address")!=origin or saved.get("serverCommit")!=SERVER_REV):
                raise Problem("缓存来自其他版本，请将同名 APK 移出 output 后重新构建。")
        if not build and sha(target)!=saved["sha"]:
            raise Problem("缓存 APK 校验不通过。请先移出保管，再重新构建。")
        minimum=reserve_mb(client,origin,lan,build)
        if shutil.disk_usage(ROOT).free<minimum*1024**2:
            raise Problem(f"当前磁盘请至少预留 {minimum} MB。Unity 安装另计。")
        for d in [OUT,CACHE,RUN/"tmp"]:d.mkdir(exist_ok=True,parents=True)
        LOG.write_bytes(b"")
        unity=source=None
        if build and client=="maj":
            unity=editor(options["unity"])
            probe=sp.run([str(unity),"-version"],timeout=60,capture_output=True,creationflags=sp.CREATE_NO_WINDOW)
            if probe.returncode or UNITY.encode() not in probe.stdout:
                raise Problem("请选择准确版本 Unity 6000.3.17f1 的 Unity.exe。")
            source=find_maj()
        elif build:source=find_adx()
        if build or (lan and not alive()):
            status("tools",20,"准备并校验构建工具")
            node,env=toolchain(build and client=="adx",lan and not alive())
            if build and client=="maj":git_for_maj(env)
        pin=""
        if lan:
            if not alive():
                status("server",42,"正在为本机准备局域网证书")
                key,cert,pin=certificate(ip)
                process=server(node,env,ip,origin,key,cert)
                LAN.update(ip=ip,process=process,pin=pin)
            pin=LAN["pin"]
            profile=dict(name="我的电脑",address=origin,fingerprint=pin)
            (OUT/"adx-server.json").write_text(json.dumps(profile,ensure_ascii=False),"utf8")
        if build:build_apk(client,source,origin,pin,env,unity,target,stamp)
        last=json.loads(stamp.read_text("utf8"))
        changed=last["address"]!=origin or last["fingerprint"]!=pin
        shutil.copyfile(ROOT/"guide/TwinBeat.zip",OUT/"TwinBeat.zip")
        if lan and not alive():raise Problem("房间服务已退出，请重试。")
        summary="两人连接自检通过，安装包已验签" if lan else "安装包已验签，公网服务请另行验证"
        status("ready",100,summary,changed=changed,filename=target.name,digest=last["sha"],cached=not build,
               origin="" if origin==BLANK else origin)
    except Exception as exc:
        if not alive():terminate()
        if not STOP.is_set():
            with LOG.open("a",encoding="utf8") as fh:traceback.print_exc(file=fh)
            status("error",TASK["progress"],str(exc) if isinstance(exc,(Problem,originals.SourceError))
                   else "构建没有完成，请查看 run/build.log 中的最后几行。",code=TASK["phase"])


class Page(BaseHTTPRequestHandler):
    def log_message(self,*args):
        pass

    def send(self,content,mime="application/json"):
        if isinstance(content,dict):
            content=json.dumps(content,ensure_ascii=False).encode("utf8")
        self.send_response(200)
        self.send_header("Content-Type",mime+"; charset=utf-8")
        self.send_header("Cache-Control","no-store")
        self.send_header("X-Frame-Options","DENY")
        self.send_header("X-Content-Type-Options","nosniff")
        self.send_header("Content-Security-Policy","default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'; base-uri 'none'; form-action 'none'; object-src 'none'")
        self.send_header("Referrer-Policy","no-referrer")
        self.send_header("Content-Length",str(len(content)))
        self.end_headers()
        with contextlib.suppress(ConnectionAbortedError,BrokenPipeError,ConnectionResetError):
            self.wfile.write(content)

    def allowed(self):
        return self.headers.get("Host")==self.server.domain and self.path.startswith("/"+TOKEN+"/")

    def do_GET(self):
        if not self.allowed():
            return self.send_error(403)
        page=self.path.split("/")[-1]
        if not page:
            page_html=(APP/"home.html").read_text("utf8")
            for token, text in (("@ADX_VERSION@",VERSIONS["adx"]),("@MAJ_VERSION@",VERSIONS["maj"]),
                                ("@REV@",REV),("@REV_SHORT@",REV[:8]),("@SERVER_REV@",SERVER_REV),
                                ("@STATE@",ORIGIN_LABEL),("@CLASS@","connected" if MODE=="github" else "cached"),
                                ("@MAJ_SOURCE@",CHANNEL["majSource"])):
                import html
                page_html=page_html.replace(token,html.escape(text,quote=True))
            return self.send(page_html.encode("utf8"),"text/html")
        if page in ("ai","helper"):
            return self.send((APP/("服务器交给AI.txt" if page=="ai" else "复制给AI.txt")).read_bytes(),"text/plain")
        if page=="state":
            with LOCK:
                elapsed=int(max(0,time.monotonic()-TASK.get("started",time.monotonic())))
                return self.send(dict(TASK,files=len(inputs()),ips=self.server.ips,elapsed=elapsed,
                                      names=self.server.names,unity=self.server.unity,revision=REV,versions=VERSIONS,source=MODE,
                                      hasMaj=(ROOT/"input/Maj-source.zip").is_file(),
                                      lanIP=LAN.get("ip","") if alive() else ""))
        self.send_error(404)

    def do_POST(self):
        if not self.allowed() or self.headers.get("Origin")!="http://"+self.server.domain:
            return self.send_error(403)
        page=self.path.split("/")[-1]
        if page=="stop":
            self.send({"ok":True})
            STOP.set()
            return
        if page=="open":
            if TASK["phase"]=="ready":
                os.startfile(str(OUT))
            self.send({"ok":True})
            return
        if page=="begin":
            try:
                size=int(self.headers.get("Content-Length",0))
                if not 1<=size<=4096:return self.send_error(400)
                options=json.loads(self.rfile.read(size).decode("utf8"))
                if not isinstance(options,dict) or set(options)!={"mode","client","ip","address","unity","agree"}:
                    return self.send_error(400)
                if options["agree"] is not True or options["mode"] not in ("lan","cloud") or options["client"] not in ("maj","adx"):
                    return self.send_error(400)
                if not all(isinstance(options[k],str) and len(options[k])<=480 for k in ("ip","address","unity")):
                    return self.send_error(400)
                if options["mode"]=="lan" and options["ip"] not in self.server.ips:return self.send_error(400)
            except (ValueError,TypeError,UnicodeError):return self.send_error(400)
            with LOCK:
                if TASK["phase"] not in ("waiting","error","ready"):return self.send_error(409)
                TASK.update(phase="check",progress=0,detail="准备开始",mode=options["mode"],client=options["client"],started=time.monotonic())
                threading.Thread(target=run,args=(options,),daemon=True).start()
            self.send({"ok":True})
            return
        if page=="reset":
            with LOCK:
                if TASK["phase"] not in ("waiting","ready","error"):return self.send_error(409)
                TASK.update(phase="waiting",progress=0,detail="等待开始",code="",changed=False,filename="")
            return self.send(dict(ok=True))
        self.send_error(404)


def contain_processes():
    # Close this console to stop the gateway and its child runtime on Windows.
    if os.name!="nt":
        return
    from ctypes import wintypes as w
    class Basic(ctypes.Structure):
        _fields_=[("per_process",ctypes.c_int64),("per_job",ctypes.c_int64),("flags",w.DWORD),
                  ("min",ctypes.c_size_t),("max",ctypes.c_size_t),("limit",w.DWORD),
                  ("affinity",ctypes.c_size_t),("priority",w.DWORD),("scheduling",w.DWORD)]
    class Limits(ctypes.Structure):
        _fields_=[("basic",Basic),("io",ctypes.c_uint64*6),("memory",ctypes.c_size_t*4)]
    kernel=ctypes.WinDLL("kernel32",use_last_error=True)
    kernel.CreateJobObjectW.restype=w.HANDLE
    kernel.GetCurrentProcess.restype=w.HANDLE
    kernel.SetInformationJobObject.argtypes=[w.HANDLE,ctypes.c_int,ctypes.c_void_p,w.DWORD]
    kernel.AssignProcessToJobObject.argtypes=[w.HANDLE,w.HANDLE]
    job=kernel.CreateJobObjectW(None,None)
    info=Limits()
    info.basic.flags=0x2000
    if job and kernel.SetInformationJobObject(job,9,ctypes.byref(info),ctypes.sizeof(info)):
        kernel.AssignProcessToJobObject(job,kernel.GetCurrentProcess())


def main():
    os.chdir(ROOT)
    RUN.mkdir(exist_ok=True)
    (ROOT/"input").mkdir(exist_ok=True)
    with ThreadingHTTPServer(("127.0.0.1",0),Page) as http:
        http.timeout=.4
        http.domain=f"127.0.0.1:{http.server_port}"
        http.ips=addresses()
        http.names=network_kinds(http.ips)
        http.unity=str(next(unity_paths(),""))
        http.ips.sort(key=lambda ip:ip not in http.names)
        url=f"http://{http.domain}/{TOKEN}/"
        print("Open on this computer / 在本机浏览器打开",url,flush=True)
        if os.environ.get("ADX_ROOM_NO_BROWSER")!="1":
            webbrowser.open(url)
        contain_processes()
        try:
            while not STOP.is_set():
                http.handle_request()
                if LAN and not alive():
                    LAN.clear()
                    if TASK["phase"]=="ready" and TASK["mode"]=="lan":
                        status("error",100,"局域网服务已退出，请重新启动。",code="server")
        except KeyboardInterrupt:
            STOP.set()
        finally:
            terminate()


if __name__=="__main__":
    main()
