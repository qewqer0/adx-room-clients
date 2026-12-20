"""Local, checked Maven files for the Unity Android build. Never change user Gradle settings."""
from __future__ import annotations
import concurrent.futures as futures
from pathlib import Path
import hashlib
import http.client
import json
import os
import re
import shutil
import threading
import time
import urllib.request
from urllib.parse import urlsplit
from originals import SourceError, sha

LOCK=Path(__file__).parent/'guide/maven-lock.json'
LOCK_SHA='624f55289b947a728ae9c104d7d5bb3f7351bb771524d663ac32422c00af1593'
GOOGLE=('https://dl.google.com/dl/android/maven2/','https://dl.google.com/android/maven2/')
CENTRAL=('https://repo.maven.apache.org/maven2/','https://repo1.maven.org/maven2/')
HOSTS={urlsplit(x).hostname for x in GOOGLE+CENTRAL}
# This file belongs to RUN/gradle only. It doesn't touch ~/.gradle or other projects.
INIT="""// ADX Room · Unity 6000.3.17f1 · Android
def localRepo = new File(gradle.gradleUserHomeDir.parentFile, 'repo')
gradle.beforeSettings { s ->
    s.pluginManagement.repositories.maven { url = localRepo.toURI() }
    s.dependencyResolutionManagement.repositories.maven { url = localRepo.toURI() }
}
"""

class Official(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,req,fp,code,msg,headers,newurl):
        u=urlsplit(newurl)
        if u.hostname not in HOSTS or u.scheme!='https' or u.port not in (None,443) or u.username or u.password:
            raise SourceError('Android 依赖下载意外跳转，已停止。')
        return super().redirect_request(req,fp,code,msg,headers,newurl)

def manifest():
    data=LOCK.read_bytes()
    if hashlib.sha256(data).hexdigest()!=LOCK_SHA:raise SourceError("Android 依赖清单校验不符，请重新解压开局包。")
    return json.loads(data)

def checked(p,n,h):
    return p.is_file() and not p.is_symlink() and p.stat().st_size==n and sha(p)==h

def prepare_paths(repo, entries, stop):
    # On Windows, resolving a not-yet-created path while a sibling worker makes
    # its parents can produce an extended \\?\ path. Build the trusted directory
    # structure once, before starting downloads. Never remove a safety check.
    root=repo.resolve(strict=True)
    targets={}
    for key in entries:
        if stop():raise SourceError('已停止。')
        fields=key.split('/')
        if (len(fields)!=4 or not all(re.fullmatch(r'[a-zA-Z0-9_+-][a-zA-Z0-9_+.~-]*',x) for x in fields)
                or any(not x for x in fields[0].split('.'))):
            raise SourceError('Android 依赖路径格式异常。')
        group,artifact,version,filename=fields
        relative='/'.join([group.replace('.','/'),artifact,version,filename])
        dest=repo/relative
        if not dest.resolve().is_relative_to(root) or dest.is_symlink():
            raise SourceError('Android 依赖缓存路径异常。')
        dest.parent.mkdir(exist_ok=True,parents=True)
        if not dest.parent.resolve(strict=True).is_relative_to(root):
            raise SourceError('Android 依赖目录超出缓存范围。')
        targets[key]=(dest,relative)
    return targets

def prepare(run,notify,stop,*,use_cache=True):
    entries=manifest()
    repo=run/'repo'
    user=run/'gradle'
    known=[p/'caches/modules-2/files-2.1' for p in (user,Path.home()/'.gradle')] if use_cache else []
    repo.mkdir(exist_ok=True,parents=True)
    if repo.resolve().parent!=run.resolve() or user.resolve().parent!=run.resolve():
        raise SourceError('Android 构建缓存目录异常。')
    targets=prepare_paths(repo,entries,stop)
    count=len(entries)
    size=sum(v[0] for v in entries.values())
    abort=threading.Event()
    def cancel():
        if stop() or abort.is_set():raise SourceError('已停止。')
    def download(roots,url,n,out):
        chunk=3*1024**2
        if out.is_file() and out.stat().st_size>=n:out.unlink()
        for retry in range(4):
            cancel()
            try:
                with out.open('ab') as w:
                    while w.tell()<n:
                        cancel()
                        pos=w.tell()
                        end=min(n,pos+chunk)
                        headers={'User-Agent':'ADX-Room-Start/2.1','Accept-Encoding':'identity'}
                        if pos or n>chunk:headers['Range']=f'bytes={pos}-{end-1}'
                        req=urllib.request.Request(roots[retry%len(roots)]+url,headers=headers)
                        with urllib.request.build_opener(Official()).open(req,timeout=18) as r:
                            if r.status==200 and not pos:
                                end=n
                            elif r.status!=206 or r.getheader('Content-Range')!=f'bytes {pos}-{end-1}/{n}':
                                raise ValueError('range')
                            began=time.monotonic()
                            while w.tell()<end:
                                cancel()
                                data=r.read(min(65536,end-w.tell()))
                                if not data:raise ValueError('short read')
                                w.write(data)
                                if time.monotonic()-began>90 and w.tell()<end:
                                    raise TimeoutError('slow download')
                            if r.read(1):raise ValueError('length')
                return
            except (OSError,http.client.HTTPException,ValueError):
                if out.exists() and out.stat().st_size>=n:out.unlink()
                if retry<3:time.sleep(.4*(retry+1))
        raise SourceError('无法获取 Android 依赖 '+out.name.removesuffix('.partial')+'。请检查 Google Maven 和 Maven Central 网络后重试，已校验的文件会保留。')
    def fetch(key):
        cancel()
        group,artifact,version,filename=key.split('/')
        dest,url=targets[key]
        n,h=entries[key]
        if not dest.resolve().is_relative_to(repo.resolve()) or dest.is_symlink():
            raise SourceError('Android 依赖缓存路径异常。')
        if checked(dest,n,h):return (n,'verified')
        part=dest.with_name(dest.name+'.partial')
        if part.is_symlink() or (part.is_file() and part.stat().st_nlink!=1):raise SourceError('Android 依赖临时路径异常。')
        # Examine only the requested version. Never read account or init files.
        for base in known:
            for p in (base/group/artifact/version).glob('*/'+filename):
                if checked(p,n,h):
                    shutil.copyfile(p,part)
                    if checked(part,n,h):
                        part.replace(dest)
                        return (n,'cache')
        roots=GOOGLE if group.startswith(('com.android','androidx.')) else CENTRAL
        download(roots,url,n,part)
        if not checked(part,n,h):
            if part.is_file():part.unlink()
            raise SourceError('Android 依赖 SHA-256 不符，已停止。请检查下载来源后重试。文件名为 '+filename)
        part.replace(dest)
        return (n,'download')
    total=0
    tally={'verified':0,'cache':0,'download':0}
    notify(0,count,0,size)
    with futures.ThreadPoolExecutor(max_workers=7) as pool:
        jobs=[pool.submit(fetch,k) for k in sorted(entries,key=lambda k:-entries[k][0])]
        try:
            for i,job in enumerate(futures.as_completed(jobs),1):
                n,reason=job.result()
                tally[reason]+=1
                total+=n
                if i==count or i%8==0 or n>1000000:notify(i,count,total,size)
        except BaseException:
            abort.set()
            for task in jobs:task.cancel()
            raise
    if total!=size:raise SourceError('Android 依赖准备不完整。')
    installer=user/'init.d/adx-room.gradle'
    if installer.is_symlink() or not installer.resolve().is_relative_to(user.resolve()):
        raise SourceError('Gradle 初始化路径异常。')
    installer.parent.mkdir(parents=True,exist_ok=True)
    if installer.exists():
        if installer.read_text('utf8')!=INIT:raise SourceError("run/gradle 中已存在其他 adx-room.gradle，请重新解压开局包。")
    else:
        with installer.open('x',encoding='utf8',newline='\n') as f:f.write(INIT)
    return tally
