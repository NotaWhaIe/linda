"""Isolated fake configfs/MIUI. No real USB, properties, mounts or camera."""
import os
from pathlib import Path
import tempfile
import subprocess as sp
import time
import signal
import sys

shell=os.environ.get('LAB_SHELL','/bin/sh')
guardian=Path(sys.argv[1]).resolve()
src=Path(__file__).resolve().parent
script=(src/'profile.sh').read_text()
assert script.count('/config/usb_gadget')==1
script=script.replace('PATH=/system/bin:/system/xbin','PATH=/usr/bin:/bin')
script=script.replace('g=/config/usb_gadget/g1\nbus=/sys/class/udc/musb-hdrc',(src/'fake_miui.sh').read_text())
assert '/config/usb_gadget' not in script and '/sys/' not in script
script=script.replace('guard;','guard; point "$1";')
script=script.replace('    failed=0', '    point before-teardown\n    failed=0').replace(
    '    # MIUI resets','    point before-pid\n    # MIUI resets')
media="""#!/usr/bin/python3
import time,os
from pathlib import Path
Path('worker').write_text(str(os.getpid()))
if Path('hang').exists(): time.sleep(20)
if Path('early').exists(): os.write(3,b'K'); time.sleep(2)
os.write(3,b'C')
ack=os.read(3,1)
if ack==b'J':
    Path('asked').touch()
    if Path('silent').exists():
        while True:
            os.write(3,b'C'); time.sleep(.025)
    os.write(3,b'K')
    ack=os.read(3,1)
assert ack==b'A'

Path('live').touch()
while True:
    if Path('quit').exists(): break
    if not Path('stall').exists(): os.write(3,b'C')
    if Path('renew').exists(): os.write(3,b'K')
    time.sleep(.025)
"""
def setup(root,old='adb',with_adb=True):
    global g,c,base,original
    base=Path(root)
    g=base/'g1'
    c=g/'configs/b.1'
    original=old
    for d in (c,g/'functions/ffs.adb',g/'os_desc',base/'prop',base/'controller'): d.mkdir(parents=True)
    (base/'linda-guardian').symlink_to(guardian)
    (base/'linda-profile').write_text(script)
    (base/'linda-uvc').write_text(media)
    (base/'linda-uvc').chmod(0o755)
    # Non-unique private tests only, never for distribution.
    (base/'linda-ids').write_text('0x1209 0x0001 '+('0x0002' if with_adb else 'off')+'\n')
    adb=old!='none'
    props={'ro.product.device':'angelican','ro.build.version.incremental':'V12.0.14.0.QCSRUXM',
           'sys.usb.configfs':'1','vendor.usb.controller':'musb-hdrc','sys.usb.config':old,
           'sys.usb.state':old,'sys.usb.ffs.ready':str(int(adb)),'init.svc.adbd':'running' if adb else 'stopped',
           'vendor.usb.acm_cnt':'0','vendor.usb.acm_enable':'0'}
    props.update({'persist.sys.usb.config':'adb' if adb else 'none','ro.adb.secure':'1','service.adb.tcp.port':'','persist.adb.tcp.port':''})
    for k,v in props.items(): (base/'prop'/k).write_text(v+'\n')
    if adb: (c/'f1').symlink_to(g/'functions/ffs.adb')
    for k,v in {'idVendor':'0x2717','idProduct':'0xff08','UDC':'musb-hdrc' if adb else '',
                'bDeviceClass':'0x00','bDeviceSubClass':'0x00','bDeviceProtocol':'0x00','os_desc/use':'0'}.items():
        (g/k).write_text(v+'\n')
    (base/'controller/state').write_text('configured\n')
    (base/'controller/current_speed').write_text('high-speed\n')

local_video=False
def run(action,cut=0):
    return sp.run([shell,'-c','exec 3>&1; exec "$0" ./linda-profile "$1" "$2" "$3"',shell,action,original,"local-video" if local_video else "normal"],
                  cwd=base,env=dict(os.environ,CUT=str(cut)),capture_output=True,timeout=4)
def ok(action):
    r=run(action)
    assert r.returncode==0,(action,r.returncode,r.stderr)
def restored():
    ok('probe')
    assert set(p.name for p in (g/'functions').iterdir())=={'ffs.adb'}
    assert set(p.name for p in c.iterdir())==({'f1'} if original!='none' else set())
def build():
    (base/'linda-profile').write_text(script.replace('exec ./linda-uvc supervised "$mode"','point end').replace('IFS= read -r go <&3','go=GO').replace('printf B >&3',':').replace('printf P >&3',':').replace('IFS= read -r arm <&3','arm=ARM'))
def until(name):
    for _ in range(250):
        if (base/name).exists():return
        time.sleep(.01)
    raise AssertionError(name)
def watchdog(binary,scenario):
    with tempfile.TemporaryDirectory() as root:
        global local_video
        call=scenario.startswith('call-')
        local_video=call or scenario.startswith('local-')
        if local_video: scenario=scenario[5 if call else 6:]
        guest=scenario.startswith('guest')
        setup(root,'none' if guest or scenario=='upgrade' else 'adb')
        if scenario=='silent': (base/'silent').touch()
        if scenario in ('renew','early'): (base/scenario).touch()
        if scenario=='timeout': (base/'hang').touch()
        p=sp.Popen([binary]+(['local-call' if call else 'local-video'] if local_video else []),cwd=base,env=dict(os.environ,CUT='0'),stdin=sp.PIPE,stdout=sp.PIPE)
        assert p.stdout.readline()==('READY '+('call-' if call else 'video-' if local_video else '')+original+'\n').encode()
        if scenario in ('bad-C','bad-D','bad-G','bad-V'):
            p.stdin.write(scenario[-1].encode());p.stdin.flush()
            assert p.wait(timeout=4)==13 and not (base/'trace').exists()
            return
        if scenario=='race':
            (base/'prop/sys.usb.config').write_text('mtp\n')
            (base/'prop/sys.usb.state').write_text('mtp\n')
        p.stdin.write(b'C' if call else b'V' if local_video else b'G' if guest or scenario=='downgrade' else b'N' if scenario=='denied' else b'D');p.stdin.flush()
        if scenario=='downgrade':
            assert p.wait(timeout=4)==13 and not (base/'trace').exists()
            restored()
            return
        if scenario=='race':
            assert p.wait(timeout=4)==17 and not (base/'trace').exists()
            assert (base/'prop/sys.usb.config').read_text().strip()=='mtp'
            return
        if scenario not in ('timeout','denied','silent','upgrade','early'):
            until('live')
            if local_video or scenario.startswith('guest'):
                assert not (base/'asked').exists() and not (c/'f3').is_symlink()
                assert (g/'idProduct').read_text()=='0x0001\n'
            else: assert (base/'asked').exists()
            if scenario in ('guardian','guest-guardian','rescue-mid'):
                w=int((base/'worker').read_text())
                parent=int(Path('/proc/%s/stat'%w).read_text().split()[3])
                assert int(Path('/proc/%s/stat'%parent).read_text().split()[3])==p.pid
                if scenario=='rescue-mid':
                    (base/'kill-at-restore').touch()
                    (base/'quit').touch()
                    until('restoring')
                os.kill(parent,signal.SIGKILL)
            if scenario=='renew':
                time.sleep(1.0)
                assert p.poll() is None
                (base/'quit').touch()
            if scenario=='kill':os.kill(int((base/'worker').read_text()),signal.SIGKILL)
            if scenario=='takeover':
                (base/'prop/sys.usb.config').write_text('none\n')
                before=(base/'trace').read_bytes()
                assert p.wait(timeout=4)==29 and before==(base/'trace').read_bytes()
                assert (base/'prop/sys.usb.config').read_text()=='none\n'
                return
            if scenario=='lost':(base/'controller/state').write_text('not attached\n')
            if scenario=='stall':(base/'stall').touch()
            if scenario in ('close','guest'):(base/'quit').touch()
            if scenario=='duplicate':
                q=sp.run([binary],cwd=base,timeout=2)
                assert q.returncode==11
                (base/'quit').touch()
        code=p.wait(timeout=6)
        assert code=={'timeout':18,'denied':13,'guardian':20,'guest-guardian':20,'rescue-mid':20,'silent':18,'upgrade':13,'early':18}.get(scenario,0),(scenario,code)
        restored()

if __name__=='__main__':
    total=rollback=0
    with tempfile.TemporaryDirectory() as tmp:
        setup(tmp);build()
        original='guest'
        assert run('start').returncode==4 and not (base/'trace').exists()
        original='adb'
        restored()
    for transient,persist in [('none','adb'),('none','mtp,adb'),('none',''),('adb','mtp,adb')]:
        with tempfile.TemporaryDirectory() as tmp:
            setup(tmp,transient);build()
            (base/'prop/persist.sys.usb.config').write_text(persist+'\n')
            assert run('probe').returncode and run('start').returncode
            assert not (base/'trace').exists()
    print('Transient or ambiguous USB profile rejected before mutation')
    for old,adb,local_video in [('adb',True,False),('none',False,False),('adb',False,True)]:
        with tempfile.TemporaryDirectory() as tmp:
            setup(tmp,old);build();ok('start')
            n=len((base/'trace').read_text().splitlines())
            assert n>25
            assert (c/'f3').is_symlink()==adb
            assert (g/'idVendor').read_text()=='0x1209\n'
            assert (g/'idProduct').read_text()==('0x0002\n' if adb else '0x0001\n')
            assert (c/'f1/streaming/uncompressed/yuyv/qvga/dwFrameInterval').read_text().strip()=='416667'
            for key, value in [('dwDefaultFrameInterval','416667'),('dwMinBitRate','29491200'),('dwMaxBitRate','29491200')]:
                assert (c/'f1/streaming/uncompressed/yuyv/qvga'/key).read_text().strip()==value
            assert (c/'f2/c_chmask').read_text().strip()=='0'
            ok('confirm');ok('check')
            if local_video:
                for key,val in {'persist.sys.usb.config':'adb','sys.usb.config':'linda','sys.usb.state':'linda','init.svc.adbd':'stopped','sys.usb.ffs.ready':'0'}.items():
                    assert (base/'prop'/key).read_text().strip()==val,key
                (base/'prop/sys.usb.ffs.ready').write_text('1')
                assert run('check').returncode
                (base/'prop/sys.usb.ffs.ready').write_text('0')
            ok('restore');restored();ok('restore')
            for cut in range(1,5 if old!='none' else 4):
                ok('start')
                r=run('restore',cut)
                assert r.returncode==-9,(old,cut,r.returncode,r.stderr)
                ok('restore');restored();rollback+=1
            for cut in range(1,n+1):
                r=run('start',cut)
                assert r.returncode==-9,(old,cut,r.returncode,r.stderr)
                ok('restore');restored();total+=1
    local_video=False
    with tempfile.TemporaryDirectory() as tmp:
        setup(tmp,'adb',False);build()
        assert run('start').returncode and not (base/'trace').exists()
    invalid=['0x2717 0xff08 0xff09','0x1209 0x0002 0x0001','0x1209 0x0001 0x0001',
             '0x1209 0x0001 0x0002\nextra','0x1209 0x0001 0x0002\r',
             '\ufeff0x1209 0x0001 0x0002','0x1209 0x0001 0x0002\0','0x1209 0x0001 0x0003']
    for bad in invalid:
        with tempfile.TemporaryDirectory() as tmp:
            setup(tmp);build()
            (base/'linda-ids').write_bytes((bad+'\n').encode())
            assert run('start').returncode==3 and not (base/'trace').exists()
    print('Both private VID/PID layouts verified, eight invalid ID files rejected before mutation')
    for fault in ('foreign','read','owner','ids','no-ffs','link','lost-adb','speed','firmware','tcp','insecure','permissive'):
        with tempfile.TemporaryDirectory() as tmp:
            setup(tmp);build()
            if fault=='foreign':(c/'f5').symlink_to(g/'functions/ffs.adb')
            if fault=='read':(base/'fail-read').touch()
            if fault=='ids':(base/'linda-ids').unlink()
            if fault=='permissive':(base/'permissive').touch()
            if fault=='tcp':(base/'prop/service.adb.tcp.port').write_text('5555\n')
            if fault=='insecure':(base/'prop/ro.adb.secure').write_text('0\n')
            if fault=='firmware':(base/'prop/ro.build.version.incremental').write_text('wrong\n')
            if fault in ('read','foreign','ids','firmware','tcp','insecure','permissive'):
                assert run('start').returncode and not (base/'trace').exists()
            elif fault=='no-ffs':
                (base/'no-ffs').touch()
                assert run('start').returncode
                ok('restore');restored()
            else:
                ok('start')
                if fault=='owner':(base/'prop/sys.usb.config').write_text('mtp\n')
                if fault=='link':
                    (c/'f1').unlink();(c/'f1').symlink_to(g/'functions/ffs.adb')
                if fault in ('owner','link'):
                    assert run('restore').returncode and (c/'f1').is_symlink()
                    assert (g/'UDC').read_text().strip()=='musb-hdrc'
                else:
                    if fault=='lost-adb':(base/'prop/sys.usb.ffs.ready').write_text('0\n')
                    if fault=='speed':(base/'controller/current_speed').write_text('full-speed\n')
                    assert run('confirm').returncode
                    ok('restore');restored()
    with tempfile.TemporaryDirectory() as tmp:
        setup(tmp);build();ok('start');ok('confirm');ok('check')
        (base/'prop/persist.sys.usb.config').write_text('mtp\n')
        assert run('check').returncode and run('restore').returncode
        assert (base/'prop/sys.usb.config').read_text().strip()=='none'
        assert (base/'prop/init.svc.adbd').read_text().strip()=='stopped'
        assert not (c/'f1').is_symlink()
    print('Developer setting revoked: no adbd restart')
    print(total,'start and',rollback,'restore SIGKILL points, three paths, idempotent restore, guest downgrade rejected, conflicts/faults OK',flush=True)
    if len(sys.argv)>1:
        for case in ('race','denied','guardian','close','timeout','kill','lost','stall','duplicate','guest','guest-guardian','silent','upgrade','expired','early','renew','takeover','rescue-mid','downgrade'):
            watchdog(str(Path(sys.argv[1]).resolve()),case)
        for case in ('bad-V','local-bad-D','local-bad-G','local-close','local-guest','local-guardian','local-rescue-mid','local-lost','local-stall','local-takeover','local-limit','bad-C','local-bad-C','call-bad-V','call-bad-D','call-bad-G','call-close','call-guest','call-guardian','call-lost','call-stall'):
            watchdog(str(Path(sys.argv[1]).resolve()),case)
        print('40 supervisor scenarios passed including standalone video and call',flush=True)
