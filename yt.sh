#!/data/data/com.termux/files/usr/bin/bash
# 听花 · Termux YouTube 播放台   用法: bash yt.sh   (更新组件: bash yt.sh -u)
D="$HOME/.tinghua"; mkdir -p "$D"
if [ ! -f "$D/.ok" ] || [ "$1" = "-u" ]; then
  echo "📦 安装组件中…"
  pkg install -y python ffmpeg nodejs-lts && pip install -U yt-dlp yt-dlp-ejs && touch "$D/.ok" || { echo "❌ 安装失败，检查网络后重试"; exit 1; }
fi
[ -d "$HOME/storage" ] || termux-setup-storage
# 桌面图标（配合 Termux:Widget）
[ "$0" -ef "$D/yt.sh" ] || cp "$0" "$D/yt.sh"
if [ ! -f "$HOME/.shortcuts/icons/听花.sh.png" ]; then
mkdir -p "$HOME/.shortcuts/icons" && chmod 700 "$HOME/.shortcuts" "$HOME/.shortcuts/icons"
printf '#!/data/data/com.termux/files/usr/bin/bash\nbash "$HOME/.tinghua/yt.sh"\n' > "$HOME/.shortcuts/听花.sh"
chmod 700 "$HOME/.shortcuts/听花.sh"
python - "$HOME/.shortcuts/icons/听花.sh.png" <<'ICON'
import sys, zlib, struct, math
N = 192
pet = [(96+44*math.cos(a), 96+44*math.sin(a)) for a in (math.radians(-90+72*i) for i in range(5))]
def px(x, y):
    if math.hypot(x-96, y-96) < 24: return (250, 214, 110)
    if any(math.hypot(x-a, y-b) < 36 for a, b in pet): return (243, 180, 196)
    return (63, 127, 107)
raw = b''.join(b'\0' + bytes(c for x in range(N) for c in px(x, y)) for y in range(N))
def chunk(t, d): return struct.pack('>I', len(d)) + t + d + struct.pack('>I', zlib.crc32(t + d))
open(sys.argv[1], 'wb').write(b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>2I5B', N, N, 8, 2, 0, 0, 0)) + chunk(b'IDAT', zlib.compress(raw)) + chunk(b'IEND', b''))
ICON
fi
# 已经在运行就直接打开网页
if python -c "import socket; socket.create_connection(('127.0.0.1', 8765), 1)" 2>/dev/null; then
  echo '听花已在运行（更新后请先到旧窗口按 Ctrl+C）'; termux-open-url http://127.0.0.1:8765; exit 0
fi
cat > "$D/app.py" <<'PY'
import json, os, re, threading, time, urllib.request, urllib.error
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs
import yt_dlp

PORT = 8765
OUT = os.path.expanduser('~/storage/downloads/听花')
if not os.path.isdir(os.path.expanduser('~/storage/downloads')):
    OUT = os.path.expanduser('~/听花')
BASE = {'quiet': True, 'no_warnings': True, 'noplaylist': True, 'js_runtimes': {'node': {}},
        'socket_timeout': 10, 'retries': 2, 'fragment_retries': 2, 'concurrent_fragment_downloads': 4, 'http_chunk_size': 10485760}
FMT = {'a': 'bestaudio[ext=m4a]/bestaudio/best', 'v': 'best[ext=mp4][vcodec!=none][acodec!=none]/18/best'}
cache, jobs, scache, ocache = {}, {}, {}, {}
CACHE_TTL = 600

def url_of(i): return 'https://www.youtube.com/watch?v=' + i

def search(q, page=0):
    hit = scache.get(q.lower())
    if hit and time.time() - hit[0] < CACHE_TTL:
        return {'items': hit[1][page*10:(page+1)*10], 'more': len(hit[1]) > (page+1)*10}
    m = re.search(r'(?:v=|youtu\.be/|shorts/|live/)([\w-]{11})', q)
    with yt_dlp.YoutubeDL({**BASE, 'extract_flat': True}) as y:
        if m:
            r = [y.extract_info(url_of(m[1]), download=False, process=False)]
        else:
            r = y.extract_info('ytsearch30:' + q, download=False)['entries']
    out = [{'id': e['id'], 'title': e.get('title') or e['id'],
             'who': e.get('channel') or e.get('uploader') or '',
             'sec': int(e.get('duration') or 0)} for e in r if len(e.get('id', '')) == 11]
    scache[q.lower()] = (time.time(), out)
    threading.Thread(target=prefetch, args=(out[:10],), daemon=True).start()
    return {'items': out[page*10:(page+1)*10], 'more': len(out) > (page+1)*10}

_sem = threading.Semaphore(4)
def prefetch(items):
    def one(v):
        with _sem:
            try: stream(v['id'], 'a')
            except Exception: pass
    for v in items: threading.Thread(target=one, args=(v,), daemon=True).start()

def stream(i, k, fresh=False):
    c = cache.get((i, k))
    if c and not fresh and time.time() - c[0] < 3000: return c[1]
    with yt_dlp.YoutubeDL({**BASE, 'format': FMT[k]}) as y:
        info = y.extract_info(url_of(i), download=False)
    cache[(i, k)] = (time.time(), info)
    return info

opts = {}

def options(i):
    hit = ocache.get(i)
    if hit and time.time() - hit[0] < CACHE_TTL: return hit[1]
    with yt_dlp.YoutubeDL(BASE) as y:
        info = y.extract_info(url_of(i), download=False)
    dur, fs = info.get('duration') or 0, info.get('formats') or []
    size = lambda f: f.get('filesize') or f.get('filesize_approx') or (f.get('tbr') or 0) * 125 * dur
    aud = [f for f in fs if f.get('vcodec') == 'none' and f.get('acodec') not in (None, 'none')]
    best = lambda ext: max([f for f in aud if f.get('ext') == ext] or aud, key=lambda f: f.get('abr') or f.get('tbr') or 0, default=None)
    m4a, opus = best('m4a'), best('webm')
    out = []
    if m4a: out.append(('m4a', '🎵 M4A 原音质', size(m4a), m4a['format_id']))
    if opus and opus.get('ext') == 'webm': out.append(('opus', '🎶 Opus 原音质', size(opus), opus['format_id']))
    if aud: out.append(('mp3', '📻 MP3 192k', dur * 24000, 'bestaudio'))
    vids = {}
    for f in fs:
        if f.get('vcodec') in (None, 'none') or not f.get('height'): continue
        h = min(f['height'], f.get('width') or f['height'])
        c = f['vcodec']
        rank = (f.get('acodec') in (None, 'none'), 2 if c.startswith('avc') else 1 if c.startswith('vp') else 0, f.get('tbr') or 0)
        if h >= 144 and (h not in vids or rank > vids[h][0]): vids[h] = (rank, f)
    for h in sorted(vids, reverse=True):
        f = vids[h][1]
        sound = m4a if f.get('acodec') in (None, 'none') else None
        fmt = f['format_id'] + ('+' + sound['format_id'] if sound else '')
        out.append((str(h), f'📺 {h}p', size(f) + (size(sound) if sound else 0), fmt))
    opts[i] = {k: fmt for k, _, _, fmt in out}
    res = [{'k': k, 'name': n, 'mb': round(z / 1048576, 1)} for k, n, z, _ in out]
    ocache[i] = (time.time(), res)
    return res

def download(i, k):
    key = i + k
    def hook(d):
        if d['status'] == 'downloading':
            jobs[key] = '下载中 ' + re.sub(r'\x1b\[[\d;]*m', '', d.get('_percent_str', '')).strip()
    o = {**BASE, 'format': opts[i][k], 'progress_hooks': [hook],
         'outtmpl': OUT + f'/%(title).80B [%(id)s {k}].%(ext)s'}
    if k in ('mp3', 'opus'):
        o['postprocessors'] = [{'key': 'FFmpegExtractAudio', 'preferredcodec': k, 'preferredquality': '192'}]
    elif k != 'm4a':
        o['merge_output_format'] = 'mp4'
    try:
        with yt_dlp.YoutubeDL(o) as y: y.download([url_of(i)])
        jobs[key] = '✅ 已保存到 ' + OUT
    except Exception as e:
        jobs[key] = '❌ ' + str(e)[:150]

PAGE = r'''<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>听花</title><style>
:root{--bg:#eef5f1;--card:#fbfefc;--ink:#243b35;--sub:#6d857d;--leaf:#3f7f6b;--petal:#f3c9d3}
@media(prefers-color-scheme:dark){:root{--bg:#1d2e2a;--card:#263a35;--ink:#e6f1ec;--sub:#a3bab2;--leaf:#8cc7b0;--petal:#8d5d6b}}
body{margin:0;background:var(--bg);color:var(--ink);font:16px/1.6 "Noto Serif CJK SC",serif;padding:20px 16px 220px;max-width:640px;margin:auto}
h1{font-weight:500;letter-spacing:.2em;margin:8px 0 14px;border-bottom:3px solid var(--petal);display:inline-block}
input{width:100%;box-sizing:border-box;padding:12px 16px;border:1px solid var(--leaf);border-radius:24px;background:var(--card);color:inherit;font:inherit}
.it{display:flex;gap:12px;padding:14px 0;border-bottom:1px dashed var(--sub)}
.it img{width:112px;height:63px;object-fit:cover;border-radius:10px}
.t{font-size:15px;line-height:1.4}.s{font-size:12px;color:var(--sub)}
button{border:0;background:none;color:var(--leaf);font:inherit;font-size:14px;padding:4px 10px 0 0}
button.q{display:block;width:100%;text-align:left;padding:8px 0;border-bottom:1px solid var(--petal)}
#dock{position:fixed;left:0;right:0;bottom:0;background:var(--card);border-top:3px solid var(--petal);padding:10px 14px;display:none}
video{width:100%;max-height:40vh}#msg{color:var(--sub);font-size:13px;margin:8px 0}
</style>
<h1>🌸 听花</h1>
<form id="f"><input id="q" placeholder="🔍 搜歌、搜视频，或粘贴链接"></form>
<div id="msg">点 🎧 只听声音，可以熄屏；点 📺 看画面。</div><div id="list"></div>
<div id="dock"><div class="t" id="now"></div><video id="p" controls playsinline preload="auto"></video>
<button id="loop">🔁 单曲循环：关</button><button id="close">✖️ 关闭</button></div>
<script>
const $=id=>document.getElementById(id);let L=[],cur=0,kind='a',page=0,lastQ='';
function el(t,c,x){const e=document.createElement(t);if(c)e.className=c;if(x)e.textContent=x;return e}
function play(n,k){if(!L[n])return;cur=n;kind=k;const v=L[n],p=$('p');$('dock').style.display='block';
 $('now').textContent='⏳ '+v.title;p.style.height=k=='a'?'44px':'auto';
 p.poster='';p.src='/s?id='+v.id+'&k='+k;p.play().catch(()=>{});
 p.onplaying=()=>$('now').textContent=(k=='a'?'🎧 ':'📺 ')+v.title;
 p.onerror=()=>$('now').textContent='❌ 播放失败，看 Termux 里的提示，或运行 bash yt.sh -u';
 if('mediaSession'in navigator){const m=navigator.mediaSession;
  m.metadata=new MediaMetadata({title:v.title,artist:v.who,artwork:[{src:'https://i.ytimg.com/vi/'+v.id+'/hqdefault.jpg'}]});
  m.setActionHandler('nexttrack',()=>play(cur+1,kind));m.setActionHandler('previoustrack',()=>play(cur-1,kind))}}
async function dl(v,k){await fetch('/d?id='+v.id+'&k='+k,{method:'POST'});
 const t=setInterval(async()=>{const s=(await(await fetch('/j?key='+v.id+k)).json()).s;$('msg').textContent=s+' · '+v.title;
 if(/^[✅❌]/.test(s))clearInterval(t)},1000)}
async function pick(v,box,btn){if(box.childElementCount){box.textContent='';return}
 btn.disabled=true;box.textContent='⏳ 正在查询大小…';
 try{const r=await(await fetch('/f?id='+v.id)).json();if(r.error)throw r.error;box.textContent='';
  r.forEach(o=>{const u=el('button','q',o.name+(o.mb?'　约 '+o.mb+' MB':'　大小未知'));u.onclick=()=>{box.textContent='';dl(v,o.k)};box.append(u)});
  if(!r.length)box.textContent='没有可下载的格式'}
 catch(x){box.textContent='❌ 查询失败：'+x}btn.disabled=false}
async function load(q,pg){$('msg').textContent='⏳ 搜索中…';
 try{const r=await(await fetch('/q?q='+encodeURIComponent(q)+'&page='+pg)).json();if(r.error)throw r.error;
 const items=r.items||r;if(pg==0){L=items;$('list').textContent=''}else L=L.concat(items);
 $('msg').textContent=L.length?'':'没有结果，换个关键词试试';
 items.forEach((v,i)=>{const n=pg*10+i;const d=el('div','it'),im=el('img'),b=el('div');im.loading='lazy';im.decoding='async';im.src='https://i.ytimg.com/vi/'+v.id+'/mqdefault.jpg';
  b.append(el('div','t',v.title),el('div','s',v.who+'  '+(v.sec?Math.floor(v.sec/60)+':'+String(v.sec%60).padStart(2,'0'):'')));
  const box=el('div','s');[['🎧 听',()=>play(n,'a')],['📺 看',()=>play(n,'v')],['⬇️ 下载',u=>pick(v,box,u)]].forEach(([x,f])=>{const u=el('button','',x);u.onclick=()=>f(u);u.onpointerdown=()=>fetch('/p?id='+v.id+'&k=a');b.append(u)});b.append(box);
  d.append(im,b);$('list').append(d)});
 let more=$('more');if(more)more.remove();
 if(r.more){more=el('button','q','⬇️ 下一页');more.id='more';more.onclick=()=>load(lastQ,++page);$('list').append(more)}
 }catch(x){$('msg').textContent='❌ 搜索失败：'+x}}
$('f').onsubmit=e=>{e.preventDefault();const q=$('q').value.trim();if(!q)return;$('q').blur();lastQ=q;page=0;load(q,0)};
$('p').onended=()=>play(cur+1,kind);
$('loop').onclick=()=>{const p=$('p');p.loop=!p.loop;$('loop').textContent='🔁 单曲循环：'+(p.loop?'开':'关')};
$('close').onclick=()=>{$('p').pause();$('dock').style.display='none'};
</script>'''

class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def send(self, body, ctype='application/json', code=200):
        b = body.encode() if isinstance(body, str) else json.dumps(body).encode()
        self.send_response(code)
        self.send_header('Content-Type', ctype + '; charset=utf-8')
        self.send_header('Content-Length', str(len(b)))
        self.end_headers(); self.wfile.write(b)
    def args(self):
        u = urlparse(self.path)
        return u.path, {k: v[0] for k, v in parse_qs(u.query).items()}
    def local(self):
        return self.headers.get('Host') in (f'127.0.0.1:{PORT}', f'localhost:{PORT}')
    def valid(self, a):
        return re.fullmatch(r'[\w-]{11}', a.get('id', '')) and a.get('k') in FMT
    def do_GET(self):
        p, a = self.args()
        if not self.local(): return self.send({}, code=403)
        try:
            if p == '/': self.send(PAGE, 'text/html')
            elif p == '/q': self.send(search(a['q'], int(a.get('page', 0))))
            elif p == '/f' and re.fullmatch(r'[\w-]{11}', a.get('id', '')): self.send(options(a['id']))
            elif p == '/j': self.send({'s': jobs.get(a.get('key'), '准备中…')})
            elif p == '/p' and self.valid(a):
                threading.Thread(target=prefetch, args=([{'id': a['id']}],), daemon=True).start(); self.send({})
            elif p == '/s' and self.valid(a): self.proxy(a['id'], a['k'])
            else: self.send({}, code=404)
        except (BrokenPipeError, ConnectionResetError): pass
        except Exception as e:
            print('⚠️', e)
            try: self.send({'error': str(e)[:200]}, code=200 if p in ('/q', '/f') else 500)
            except OSError: pass
    def do_POST(self):
        p, a = self.args()
        o = self.headers.get('Origin')
        if not (self.local() and p == '/d' and a.get('k') in opts.get(a.get('id'), {})) or (o and urlparse(o).netloc != self.headers.get('Host')):
            return self.send({}, code=403)
        key = a['id'] + a['k']
        if not jobs.get(key, '✅').startswith(('准', '下')):
            jobs[key] = '准备中…'
            threading.Thread(target=download, args=(a['id'], a['k']), daemon=True).start()
        self.send({})
    def proxy(self, i, k):
        m = re.match(r'bytes=(\d*)-(\d*)', self.headers.get('Range', ''))
        start = int(m[1] or 0) if m else 0
        end = start + 8 * 1024 * 1024 - 1
        if m and m[2]: end = min(end, int(m[2]))
        for retry in (False, True):
            info = stream(i, k, retry)
            req = urllib.request.Request(info['url'], headers={**info.get('http_headers', {}), 'Range': f'bytes={start}-{end}'})
            try:
                r = urllib.request.urlopen(req, timeout=30); break
            except urllib.error.HTTPError as e:
                if retry or e.code != 403: raise
        with r:
            self.send_response(r.status)
            ext = info.get('ext')
            self.send_header('Content-Type', 'audio/webm' if k == 'a' and ext == 'webm' else ('audio/mp4' if k == 'a' else 'video/mp4'))
            for h in ('Content-Length', 'Content-Range'):
                if r.headers.get(h): self.send_header(h, r.headers[h])
            self.send_header('Accept-Ranges', 'bytes'); self.end_headers()
            while chunk := r.read(262144): self.wfile.write(chunk)

os.makedirs(OUT, exist_ok=True)
s = ThreadingHTTPServer(('127.0.0.1', PORT), H)
print(f'🌸 听花已启动：http://127.0.0.1:{PORT}   (Ctrl+C 退出)')
threading.Timer(1, lambda: os.system(f'termux-open-url http://127.0.0.1:{PORT} 2>/dev/null')).start()
try: s.serve_forever()
except KeyboardInterrupt: pass
PY
command -v termux-wake-lock >/dev/null && termux-wake-lock
trap 'command -v termux-wake-unlock >/dev/null && termux-wake-unlock' EXIT
python "$D/app.py"
