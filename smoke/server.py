"""A pretend Xtream provider for testing."""
import base64, json, os, re, select, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs
M='smoke/media'; lock=threading.Lock(); S={'live':0,'livemax':0,'allts':bool(os.environ.get('ALLTS')),'now':0,'max':0,'log':[],'dropped':[]}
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
    if a=='get_vod_info': return {'info':{'plot':'A film.','duration':'00:02:00'},'movie_data':{'container_extension':'mp4'}}
    if a=='get_series_info': return {'info':{'name':'Hockey Stories','plot':'Stories.'},'episodes':{str(s):[{'id':str(s*100+e+200),'episode_num':e,'season':s,'title':f'Part {e}','container_extension':'mp4','info':{}} for e in (1,2,3)] for s in (1,2)}}
    if a in('get_short_epg','get_simple_data_table'):
        c=int(q['stream_id'][0]); return {'epg_listings':[{'title':b(t),'description':b('About it'),'start_timestamp':str(x),'stop_timestamp':str(y)} for x,y,t in prog(c) if y>now]}
    return []
class H(BaseHTTPRequestHandler):
    protocol_version='HTTP/1.1'
    def log_message(self,*a): pass
    def out(self,data,ct='application/json'):
        self.send_response(200); self.send_header('Content-Type',ct); self.send_header('Content-Length',str(len(data))); self.end_headers(); self.wfile.write(data)
    def do_GET(self):
        u=urlparse(self.path); q=parse_qs(u.query); p=u.path
        try:
            if p=='/player_api.php': return self.out(json.dumps(api(q.get('action',[None])[0],q)).encode())
            if p=='/xmltv.php':
                f=lambda t: time.strftime('%Y%m%d%H%M%S +0000',time.gmtime(t))
                return self.out(('<tv>'+''.join(f'<programme start="{f(x)}" stop="{f(y)}" channel="ch{c}"><title>{t}</title></programme>' for c in range(1,9) for x,y,t in prog(c))+'</tv>').encode(),'text/xml')
            if p=='/stats': return self.out(json.dumps(S).encode())
            if p=='/allts': S['allts']=S['steady']='on' in q; return self.out(b'{}')
            if p=='/conns': return self.out(json.dumps([S['live'],S['livemax']]).encode())
            if p=='/connsreset': S['livemax']=S['live']; return self.out(b'{}')
            if p=='/reset': S.update(max=0,log=[]); return self.out(b'{}')
            m=re.match(r'/live/u/p/(\d+)\.m3u8',p)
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
                        i%=96; self.wfile.write(d[i*step:(i+1)*step])
                        if select.select([self.connection],[],[],0.5)[0]: return # hung up
                finally:
                    with lock: S['live']-=1
                return
            m=re.match(r'/live/u/p/(seg\d+\.ts)',p)
            if m: return self.out(open(f'{M}/{m[1]}','rb').read(),'video/mp2t')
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
                c=data[pos:pos+32768]; self.wfile.write(c); pos+=len(c)
                if slow: time.sleep(32768/(n/25))
        finally:
            with lock: S['now']-=1; S['log'].append(f'{time.time()-now:.1f} close {kind} {i} at {pos if "pos" in dir() else "?"}')
            self.close_connection=True
ThreadingHTTPServer(('0.0.0.0',8765),H).serve_forever()
