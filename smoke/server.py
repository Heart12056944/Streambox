"""A pretend Xtream provider for testing."""
import base64, json, os, re, select, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs
M='smoke/media'; lock=threading.Lock(); S={'live':0,'livemax':0,'allts':bool(os.environ.get('ALLTS')),'now':0,'max':0,'log':[],'dropped':[],'stall':0,'dead':0,'kbps':0,'var':False,'nohls':False,'osleft':5,'os':[]}
def b(s): return base64.b64encode(s.encode()).decode()
now=int(time.time()); half=now-now%1800
SHOWS=['NHL Hockey : Utah Mammoth at Vancouver Canucks','SC','2027 IIHF World Junior Championship : Canada vs. Sweden','The Office']
def prog(c): return [(half+i*1800, half+(i+1)*1800, SHOWS[(i+c)%4]) for i in range(-2,60)]
def api(a,q):
    if a is None: return {'user_info':{'auth':1,'status':'Active','exp_date':str(now+9e6//1),'max_connections':'1','active_cons':'0'},'server_info':{'timezone':'UTC'}}
    if a=='get_live_categories': return [{'category_id':'1','category_name':'Sports'},{'category_id':'4','category_name':'NHL Stanley Cup'}]
    if a=='get_vod_categories': return [{'category_id':'2','category_name':'Films'}]
    if a=='get_series_categories': return [{'category_id':'3','category_name':'Shows'}]
    if a=='get_live_streams': return [{'num':i,'name':f'Hockey Channel {i}','stream_id':i,'stream_icon':'','epg_channel_id':f'ch{i}','category_id':'1','tv_archive':0,'added':'1'} for i in range(1,9)]+[{'num':20+k,'name':n,'stream_id':20+k,'stream_icon':'','epg_channel_id':None,'category_id':'4','tv_archive':0,'added':'1'} for k,n in enumerate(['NHL 01 : Columbus Blue Jackets @ Boston Bruins','NHL 02 : Dallas Stars @ Ottawa Senators @ '+time.strftime('%H:%M',time.gmtime(half+5400))+' UTC','NHL 03 : Utah Mammoth @ Vancouver Canucks','NHL 04 :'])]
    if a=='get_vod_streams': return [{'name':n,'stream_id':100+i,'stream_icon':'','category_id':'2','container_extension':'mp4','rating':'7.5','added':'1'} for i,n in enumerate(['Hockey Movie','Slow Movie','Wizard School 1','Wizard School 2'])]
    if a=='get_series': return [{'name':'Hockey Stories','series_id':50,'cover':'','category_id':'3','rating':'8','last_modified':'1'}]*2
    if a=='get_vod_info': return {'info':{'plot':'A film.','duration':'00:02:00',**({'tmdb_id':'603'} if q.get('vod_id',[''])[0]=='100' else {})},'movie_data':{'container_extension':'mp4'}}
    if a=='get_series_info': return {'info':{'name':'Hockey Stories','plot':'Stories.','tmdb':'777'},'episodes':{str(s):[{'id':str(s*100+e+200),'episode_num':e,'season':s,'title':f'Part {e}','container_extension':'mp4','info':{}} for e in (1,2,3)] for s in (1,2)}}
    if a in('get_short_epg','get_simple_data_table'):
        c=int(q['stream_id'][0]); return {'epg_listings':[{'title':b(t),'description':b('About it'),'start_timestamp':str(x),'stop_timestamp':str(y)} for x,y,t in prog(c) if y>now]}
    return []
# ---------- OpenSubtitles, as far as the apps use it ----------
def vhash(f):
    import struct
    d=open(f,'rb').read(); n=len(d)+sum(struct.unpack('<8192Q',d[:65536]))+sum(struct.unpack('<8192Q',d[-65536:])); return '%016x'%(n&(2**64-1))
def sub(i,title,lang='en',dl=100,files=1,year=None,se=None,**k):
    f={'title':title if not se else f'Part {se[1]}','movie_name':f'{year} - {title}' if year else title,'year':year,**({'parent_title':title,'season_number':se[0],'episode_number':se[1]} if se else {})}
    return {'id':str(i),'type':'subtitle','attributes':{'language':lang,'download_count':dl,'hearing_impaired':False,'foreign_parts_only':False,'machine_translated':False,'ai_translated':False,'from_trusted':False,'release':f'Release {i}','feature_details':f,'files':[{'file_id':i*10+j,'cd_number':j+1,'file_name':f'{i}.srt'} for j in range(files)],**k}}
def osfind(g):
    se=(int(g['season_number']),int(g['episode_number'])) if 'season_number' in g else None
    if g.get('tmdb_id')=='603':
        out=[sub(1,'Hockey Movie',dl=9999,hearing_impaired=True),sub(2,'Hockey Movie',dl=500),sub(3,'Hockey Movie',dl=400),sub(4,'Hockey Movie',dl=99999,machine_translated=True),sub(5,'Hockey Movie','fr',dl=99999),sub(6,'Hockey Movie',dl=99999,files=2)]
        return out+([sub(7,'Hockey Movie',dl=1,moviehash_match=True)] if g.get('moviehash')==vhash(M+'/movie.mp4') else [])
    if g.get('parent_tmdb_id')=='777' and se: return [sub(100*se[0]+se[1],'Hockey Stories',se=se),sub(90,'Hockey Stories',dl=9999,se=(se[0],se[1]+1))]
    if g.get('query')=='wizard school 1': return [sub(20,'Wizard School',dl=9999),sub(21,'Wizard School 1')]
    return []
def srt(i): t=lambda k:'%02d:%02d:%02d,%03d'%(k//3600000,k//60000%60,k//1000%60,k%1000); return '\ufeff'+'\r\n'.join(f'{k+1}\r\n{t(k*2000)} --> {t(k*2000+1900)}\r\n<i>File {i//10}</i>, line {k+1}\r\n{{\\an8}}caf\u00e9\r\n' for k in range(60))
class H(BaseHTTPRequestHandler):
    def do_POST(self):
        self.t0=time.time(); d=json.loads(self.rfile.read(int(self.headers.get('Content-Length') or 0)) or b'{}'); p=self.path
        say=lambda code,x: (self.send_response(code),self.send_header('Content-Type','application/json'),self.send_header('Content-Length',str(len(json.dumps(x)))),self.end_headers(),self.wfile.write(json.dumps(x).encode()))
        if self.headers.get('Api-Key')!='test' or not (self.headers.get('User-Agent') or '').startswith('Streambox v'): return say(403,{'message':'You cannot consume this service'})
        if p=='/os/login': return say(200,{'user':{'allowed_downloads':20},'token':'tok','status':200,'base_url':'api.example.com'}) if d=={'username':'logan','password':'right'} else say(401,{'message':'Error, invalid username/password'})
        if p=='/os/download':
            me=self.headers.get('Authorization')=='Bearer tok'; S['os'].append(f"download {d['file_id']}{' signed in' if me else ''}")
            if not me and S['osleft']<1: return say(406,{'message':'You have downloaded your allowed 5 subtitles for 24h.','remaining':-1,'reset_time':'07 hours and 30 minutes'})
            S['osleft']-=0 if me else 1; return say(200,{'link':f"http://{self.headers['Host']}/osfile/{d['file_id']}.srt",'file_name':'x.srt','remaining':S['osleft']})
        say(404,{})
    protocol_version='HTTP/1.1'
    def log_message(self,*a): pass
    def out(self,data,ct='application/json'):
        self.send_response(200); self.send_header('Content-Type',ct); self.send_header('Content-Length',str(len(data))); self.end_headers(); self.push(data) if 'seg' in self.path else self.wfile.write(data)
    def push(self,data):
        """Sends it as badly as the connection was told to be."""
        for i in range(0,len(data),8192):
            while time.time()<S['stall'] or self.t0<S['dead']:
                if select.select([self.connection],[],[],0.1)[0]: raise BrokenPipeError
            self.wfile.write(data[i:i+8192])
            if S['kbps']: time.sleep(65.5/S['kbps'])
    def do_GET(self):
        self.t0=time.time()
        u=urlparse(self.path); q=parse_qs(u.query); p=u.path
        try:
            if p=='/player_api.php': return self.out(json.dumps(api(q.get('action',[None])[0],q)).encode())
            if p=='/xmltv.php':
                f=lambda t: time.strftime('%Y%m%d%H%M%S +0000',time.gmtime(t))
                return self.out(('<tv>'+''.join(f'<programme start="{f(x)}" stop="{f(y)}" channel="ch{c}"><title>{t}</title></programme>' for c in range(1,9) for x,y,t in prog(c))+'</tv>').encode(),'text/xml')
            if p=='/stats': return self.out(json.dumps(S).encode())
            if p=='/os/subtitles':
                g={k:v[0] for k,v in q.items()}; S['os'].append('search '+' '.join(f'{k}={v}' for k,v in g.items()))
                if self.headers.get('Api-Key')!='test' or list(g)!=sorted(g): return self.send_error(403)
                return self.out(json.dumps({'total_pages':1,'total_count':1,'per_page':50,'page':1,'data':osfind(g)}).encode())
            if p.startswith('/osfile/'): return self.out(srt(int(p[8:-4])).encode('utf-8'),'text/plain')
            if p=='/oslog': # ?left=n
                x=S['os']; S['os']=[]; S['osleft']=int(q.get('left',['5'])[0]); return self.out(json.dumps(x).encode())
            if p=='/weak': # ?stall=secs: nothing moves for a while. ?dead=1: what's open now goes silent for good. ?kbps=n ?var=1
                now2=time.time(); g=lambda k: float(q.get(k,['0'])[0])
                S.update(stall=now2+g('stall') if 'stall' in q else S['stall'],dead=now2 if g('dead') else S['dead'],kbps=g('kbps') if 'kbps' in q else S['kbps'],var=bool(g('var')) if 'var' in q else S['var'],nohls=bool(g('nohls')) if 'nohls' in q else S['nohls']); return self.out(b'{}')
            if p=='/allts': S['allts']=S['steady']='on' in q; return self.out(b'{}')
            if p=='/conns': return self.out(json.dumps([S['live'],S['livemax']]).encode())
            if p=='/connsreset': S['livemax']=S['live']; return self.out(b'{}')
            if p=='/reset': S.update(max=0,log=[]); return self.out(b'{}')
            if p.startswith('/live/'):
                while time.time()<S['stall']: time.sleep(0.1)
            if S['nohls'] and '.m3u8' in p: return self.send_error(404)
            if S['var'] and re.match(r'/live/u/p/\d+\.m3u8',p):
                n=p.split('/')[-1]; return self.out(f'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1250000,RESOLUTION=640x360\nhi/{n}\n#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=9999999,BANDWIDTH=220000,RESOLUTION=320x180\nlo/{n}\n'.encode(),'application/x-mpegURL')
            m=re.match(r'/live/u/p/(?:(?:hi|lo)/)?(\d+)\.m3u8',p)
            if m: # a real live list: the newest pieces, going round the clip for ever
                k=int((time.time()-now)/4)+3; n=len([f for f in os.listdir(M) if f.startswith('seg')])
                return self.out(('#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:%d\n'%k+''.join(('#EXT-X-DISCONTINUITY\n' if (k+j)%n==0 else '')+'#EXTINF:4.0,\nseg%03d.ts\n'%((k+j)%n) for j in range(6))).encode(),'application/x-mpegURL')
            m=re.match(r'/live/u/p/\d+\.ts$' if S['allts'] else r'/live/u/p/5\.ts$',p)
            if m: # one endless stream, cut off the first time
                d=b''.join(open(f'{M}/seg{i:03d}.ts','rb').read() for i in range(12)); cut='rec' not in S['dropped'] and not S.get('steady'); cut and S['dropped'].append('rec')
                self.send_response(200); self.send_header('Content-Type','video/mp2t'); self.send_header('Connection','close'); self.end_headers(); self.close_connection=True
                step=len(d)//96
                with lock: S['live']+=1; S['livemax']=max(S['livemax'],S['live'])
                try:
                    for i in range(96*20):
                        if cut and i==12: return
                        i%=96; self.push(d[i*step:(i+1)*step])
                        if select.select([self.connection],[],[],0.5)[0]: return # hung up
                finally:
                    with lock: S['live']-=1
                return
            m=re.match(r'/live/u/p/(?:hi/)?((?:lo/)?seg\d+\.ts)',p)
            if m: # honours Range, so the rest of a piece can be asked for
                d=open(f'{M}/{m[1]}','rb').read(); r=re.match(r'bytes=(\d+)-',self.headers.get('Range') or ''); at=int(r[1]) if r else 0; S['log'].append(f'piece {m[1]} from {at}')
                self.send_response(206 if at else 200); self.send_header('Content-Type','video/mp2t'); self.send_header('Content-Length',str(len(d)-at)); at and self.send_header('Content-Range',f'bytes {at}-{len(d)-1}/{len(d)}'); self.end_headers(); return self.push(d[at:])
            m=re.match(r'/(movie|series)/u/p/(\d+)\.mp4',p)
            if m: return self.media(m[1],int(m[2]))
            self.send_error(404)
        except (BrokenPipeError,ConnectionResetError): pass
    def media(self,kind,i):
        f=f'{M}/movie.mp4' if kind=='movie' else f'{M}/ep.mp4'; data=open(f,'rb').read(); n=len(data); start=0
        r=self.headers.get('Range'); 
        if r: start=int(re.match(r'bytes=(\d+)-',r)[1])
        if start>=n: self.send_response(416); self.send_header('Content-Length','0'); self.end_headers(); return
        dl='Streambox' in (self.headers.get('User-Agent') or '') and self.headers.get('Icy-MetaData') is None and self.headers.get('Accept-Encoding')=='gzip'
        with lock: S['now']+=1; S['max']=max(S['max'],S['now']); S['log'].append(f'{time.time()-now:.1f} open {kind} {i} from {start} hdr={dict(self.headers)}')
        try:
            self.send_response(206 if r else 200); self.send_header('Accept-Ranges','bytes'); self.send_header('Content-Type','video/mp4'); self.send_header('Content-Length',str(n-start))
            if r: self.send_header('Content-Range',f'bytes {start}-{n-1}/{n}')
            self.end_headers(); pos=start; drop=kind=='series' and i==301 and 301 not in S['dropped']
            slow=i==101
            while pos<n:
                if drop and pos>n*0.4: S['dropped'].append(301); S['log'].append('dropped 301'); self.connection.close(); return
                c=data[pos:pos+32768]; self.push(c); pos+=len(c)
                if slow: time.sleep(32768/(n/25))
        finally:
            with lock: S['now']-=1; S['log'].append(f'{time.time()-now:.1f} close {kind} {i} at {pos if "pos" in dir() else "?"}')
            self.close_connection=True
ThreadingHTTPServer(('0.0.0.0',8765),H).serve_forever()
