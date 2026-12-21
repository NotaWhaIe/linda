// Android arm64, fixed g1 profile: UVC 1.0 first, UAC2 IN, optional FunctionFS.
// stdin: type byte V + 153600 bytes, A + 960 bytes, S = revoke, H = heartbeat.
// stdout: connected, session number (0 if idle), mic demand, video/audio progress.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/usb/g_uvc.h>
#include <linux/usb/video.h>
#include <linux/videodev2.h>
#include <poll.h>
#include <sound/asound.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/utsname.h>
#include <time.h>
#include <unistd.h>
#include <assert.h>

enum { FRAME=320*240*2, BLOCK=960, NBUF=3, OUTPUT=V4L2_BUF_TYPE_VIDEO_OUTPUT };
static const struct uvc_streaming_control fixed = {
    .bmHint=1, .bFormatIndex=1, .bFrameIndex=1, .dwFrameInterval=416667,
    .dwMaxVideoFrameSize=FRAME, .dwMaxPayloadTransferSize=512, .dwClockFrequency=48000000
};
static struct uvc_request_data reply(struct usb_ctrlrequest q, unsigned *pending) {
    struct uvc_request_data r={.length=-EL2HLT};
    unsigned cs=q.wValue>>8;
    *pending=0;
    if(q.wIndex!=1 || (q.wValue&255) || (cs!=1 && cs!=2)) return r;
    if(q.bRequestType==0x21 && q.bRequest==UVC_SET_CUR && q.wLength==26) {
        *pending=cs; r.length=26;
    } else if(q.bRequestType==0xa1) {
        switch(q.bRequest) {
        case UVC_GET_LEN: r.length=2; r.data[0]=26; break;
        case UVC_GET_INFO: r.length=1; r.data[0]=3; break;
        case UVC_GET_RES: r.length=26; break;
        case UVC_GET_MIN: case UVC_GET_MAX: case UVC_GET_DEF: case UVC_GET_CUR:
            r.length=26; memcpy(r.data,&fixed,26); break;
        }
        if(r.length>q.wLength) r.length=q.wLength;
    }
    return r;
}
static bool valid_commit(struct uvc_request_data d) {
    return d.length==26 && !memcmp(d.data+2,(const char*)&fixed+2,6);
}
static void black(unsigned char *p) {
    for(int i=0;i<FRAME;i+=2){p[i]=16;p[i+1]=128;}
}
static void exact(struct snd_pcm_hw_params *p,int k,unsigned v) {
    struct snd_interval *i=&p->intervals[k-SNDRV_PCM_HW_PARAM_FIRST_INTERVAL];
    i->min=i->max=v; i->integer=1;
}
static void mask(struct snd_pcm_hw_params *p,int k,unsigned v) {
    struct snd_mask *m=&p->masks[k-SNDRV_PCM_HW_PARAM_FIRST_MASK];
    memset(m,0,sizeof(*m)); m->bits[v/32]=1U<<(v%32);
}
static struct snd_pcm_hw_params params(void) {
    struct snd_pcm_hw_params p={.rmask=~0U};
    memset(p.masks,255,sizeof(p.masks));
    for(unsigned i=0;i<sizeof(p.intervals)/sizeof(*p.intervals);i++) p.intervals[i].max=~0U;
    mask(&p,SNDRV_PCM_HW_PARAM_ACCESS,SNDRV_PCM_ACCESS_RW_INTERLEAVED);
    mask(&p,SNDRV_PCM_HW_PARAM_FORMAT,SNDRV_PCM_FORMAT_S16_LE);
    mask(&p,SNDRV_PCM_HW_PARAM_SUBFORMAT,SNDRV_PCM_SUBFORMAT_STD);
    exact(&p,SNDRV_PCM_HW_PARAM_CHANNELS,1);
    exact(&p,SNDRV_PCM_HW_PARAM_RATE,48000);
    exact(&p,SNDRV_PCM_HW_PARAM_PERIOD_SIZE,480);
    exact(&p,SNDRV_PCM_HW_PARAM_PERIODS,4);
    return p;
}
#ifndef TEST
static long ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC,&t);
    return t.tv_sec*1000+t.tv_nsec/1000000;
}
static bool pcm_prepare(int fd) {
    struct snd_pcm_hw_params hw=params();
    // Reserve 20 ms of jitter margin before starting this 40 ms PCM ring.
    struct snd_pcm_sw_params sw={.period_step=1,.avail_min=BLOCK/2,
        .start_threshold=3*(BLOCK/2),.stop_threshold=4*(BLOCK/2)};
    return ioctl(fd,SNDRV_PCM_IOCTL_HW_PARAMS,&hw)==0 &&
           ioctl(fd,SNDRV_PCM_IOCTL_SW_PARAMS,&sw)==0 &&
           ioctl(fd,SNDRV_PCM_IOCTL_PREPARE,0)==0;
}
static int pcm_open(void) {
    for(int i=0;i<32;i++) {
        char path[80];
        snprintf(path,sizeof(path),"/dev/snd/controlC%d",i);
        int c=open(path,O_RDONLY|O_NONBLOCK);
        if(c<0) continue;
        struct snd_ctl_card_info info={0};
        int ok=ioctl(c,SNDRV_CTL_IOCTL_CARD_INFO,&info)==0 &&
            !strcmp((char*)info.driver,"UAC2_Gadget") && !strcmp((char*)info.name,"UAC2_Gadget");
        close(c);
        if(!ok) continue;
        snprintf(path,sizeof(path),"/dev/snd/pcmC%dD0p",i);
        int f=open(path,O_WRONLY|O_NONBLOCK);
        struct snd_pcm_info pi={0};
        if(f>=0 && ioctl(f,SNDRV_PCM_IOCTL_INFO,&pi)==0 && !strcmp((char*)pi.id,"UAC2 PCM") &&
           pcm_prepare(f)) return f;
        if(f>=0) close(f);
        break;
    }
    return -1;
}
static bool demand(void) {
    char v=0;
    int f=open("/sys/module/usb_f_uac2/parameters/host_capture",O_RDONLY);
    if(f<0) return false;
    int n=read(f,&v,1);close(f);
    return n==1 && v=='Y';
}
static unsigned char *buf[NBUF], frame[FRAME], __attribute__((aligned(8))) input[FRAME+5];
static int v=-1, a=-1;
static bool streaming, connected, committed, enabled;
static unsigned pending, generation, frames;
static long next_tick, began, progress, fresh, sent, heard, written;
static snd_pcm_uframes_t last_hw;
static bool published[NBUF];
#ifdef LINDA_AUDIO
// A USB capture interface has its own generation, independent of STREAMON.
static unsigned mic_generation;
static bool host_mic;
#endif
static void mute_streams(void) {
    if(a>=0){ioctl(a,SNDRV_PCM_IOCTL_DROP);close(a);a=-1;}
    fresh=sent=heard=written=0;
    last_hw=0;
    memset(published,0,sizeof(published));
    black(frame);
}
static void reset(void) {
    if(streaming) {
        int type=OUTPUT;
        if(ioctl(v,VIDIOC_STREAMOFF,&type)<0) exit(11);
    }
    streaming=enabled=false;
    mute_streams();
}
static void queue(unsigned index,bool live) {
    if(index>=NBUF) exit(12);
    struct v4l2_buffer b={.type=OUTPUT,.memory=V4L2_MEMORY_MMAP,.index=index,.bytesused=FRAME};
    published[index]=live;
    if(live) memcpy(buf[index],frame,FRAME); else black(buf[index]);
    if(ioctl(v,VIDIOC_QBUF,&b)<0) exit(13);
}
static void init_video(void) {
    for(int attempt=0;attempt<30 && v<0;attempt++){
    if(attempt) usleep(50000);
    for(int i=0;i<64;i++){
        char path[96],name[32]={0};
        snprintf(path,sizeof(path),"/sys/class/video4linux/video%d/name",i);
        int fd=open(path,O_RDONLY);
        if(fd<0) continue;
        int n=read(fd,name,sizeof(name)-1);close(fd);
        if(n<1 || strcmp(name,"musb-hdrc\n")) continue;
        snprintf(path,sizeof(path),"/dev/video%d",i);
        v=open(path,O_RDWR|O_NONBLOCK);
        if(v<0) continue;
        struct v4l2_capability cap={0};
        if(ioctl(v,VIDIOC_QUERYCAP,&cap)==0 && !strcmp((char*)cap.driver,"g_uvc")) break;
        close(v);v=-1;
    }
    }
    if(v<0) exit(2);
    for(unsigned e=UVC_EVENT_FIRST;e<=UVC_EVENT_LAST;e++){
        struct v4l2_event_subscription sub={.type=e};
        if(ioctl(v,VIDIOC_SUBSCRIBE_EVENT,&sub)<0) exit(3);
    }
    struct v4l2_format fmt={.type=OUTPUT,.fmt.pix={.width=320,.height=240,
        .pixelformat=V4L2_PIX_FMT_YUYV,.field=V4L2_FIELD_NONE,.sizeimage=FRAME}};
    struct v4l2_requestbuffers r={.type=OUTPUT,.memory=V4L2_MEMORY_MMAP,.count=NBUF};
    if(ioctl(v,VIDIOC_S_FMT,&fmt)<0 || fmt.fmt.pix.sizeimage!=FRAME ||
       ioctl(v,VIDIOC_REQBUFS,&r)<0 || r.count!=NBUF) exit(4);
    for(unsigned i=0;i<NBUF;i++){
        struct v4l2_buffer b={.type=OUTPUT,.memory=V4L2_MEMORY_MMAP,.index=i};
        if(ioctl(v,VIDIOC_QUERYBUF,&b)<0 || b.length<FRAME) exit(5);
        buf[i]=mmap(NULL,b.length,PROT_READ|PROT_WRITE,MAP_SHARED,v,b.m.offset);
        if(buf[i]==MAP_FAILED) exit(6);
    }
}
static bool disconnected;
static void event(void) {
    struct v4l2_event e={0};
    if(ioctl(v,VIDIOC_DQEVENT,&e)<0) exit(7);
    struct uvc_event u;
    memcpy(&u,e.u.data,sizeof(u));
    switch(e.type) {
    case UVC_EVENT_CONNECT: connected=u.speed==USB_SPEED_HIGH; committed=false; break;
    case UVC_EVENT_DISCONNECT: reset(); disconnected=true; connected=committed=false; pending=0; break;
    case UVC_EVENT_SETUP: {
        struct uvc_request_data r=reply(u.req,&pending);
        if(ioctl(v,UVCIOC_SEND_RESPONSE,&r)<0 && r.length>=0) exit(8);
        break;
    }
    case UVC_EVENT_DATA:
        if(pending==2) committed=valid_commit(u.data);
        pending=0; break;
    case UVC_EVENT_STREAMON: {
        if(!connected || streaming) exit(9);
        for(unsigned i=0;i<NBUF;i++) queue(i,false);
        int type=OUTPUT;
        if(ioctl(v,VIDIOC_STREAMON,&type)<0) exit(10);
        began=progress=ms(); next_tick=0; frames=0; streaming=true; generation++;
        break;
    }
    case UVC_EVENT_STREAMOFF: reset(); break;
    }
}
static void media(long now,unsigned n,bool mic) {
    if(input[0]=='S'){mute_streams();return;}
    uint32_t id;
    memcpy(&id,input+1,4);
#ifdef LINDA_AUDIO
    if(input[0]=='M'){
        if(!mic || !id || id!=mic_generation || enabled || !demand()) return;
    }else
#endif
    {
    if(!enabled || id!=generation || now-progress>350) return;
    if(n==FRAME){memcpy(frame,input+5,n); fresh=now;return;}
    if(!mic || !sent || now-sent>300) return;
    }
    if(a<0){ a=pcm_open(); last_hw=0; }
    if(a<0) return;
    struct snd_pcm_status s={0};
    if(ioctl(a,SNDRV_PCM_IOCTL_STATUS,&s)==0 &&
       (s.state==SNDRV_PCM_STATE_PREPARED || s.state==SNDRV_PCM_STATE_RUNNING)) {
        if(s.state==SNDRV_PCM_STATE_RUNNING) {
            if(s.hw_ptr!=last_hw) heard=now;
            last_hw=s.hw_ptr;
        }
        // A nonblocking write to a nearly full ring can otherwise accept a partial block.
        if(s.avail<BLOCK/2) return;
        struct snd_xferi x={.buf=input+5,.frames=BLOCK/2};
        int rc=ioctl(a,SNDRV_PCM_IOCTL_WRITEI_FRAMES,&x);
        if(rc==0 && x.result==BLOCK/2){written=now;return;}
        if(rc<0 && errno==EAGAIN) return;
    }
    close(a);a=-1;heard=0;
}
static void complete(unsigned index,long now) {
    if(index>=NBUF) exit(15);
    progress=now;
    enabled=committed && ++frames>=17 && now-began>=1200;
    bool live=enabled && fresh && now-fresh<250;
    if(published[index]) sent=now;
    queue(index,live);
    // One tick is 1/24 ms. Keep fractional deadlines and skip missed slots.
    if (!next_tick) next_tick=now*24;
    next_tick+=1000;
    if(next_tick<=now*24) next_tick=now*24+1000;
}
static bool heartbeat(int channel,int output,bool *approved,bool *proving) {
    if(write(channel,connected?"C":"W",1)!=1) return false;
    if(!connected || *approved) return true;
    char ack;
    ssize_t n=recv(channel,&ack,1,MSG_DONTWAIT);
    if(n<0) return errno==EAGAIN;
    if(n!=1) return false;
    if(ack=='A') *approved=true;
    else if(ack=='J' && !*proving){
        if(write(output,"PROVE\n",6)!=6) return false;
        *proving=true;
    } else return false;
    return true;
}
int main(int argc,char **argv) {
    if(argc!=3 || strcmp(argv[1],"supervised")) return 1;
    const bool local_video=!strcmp(argv[2],"local-video");
    const bool standalone=local_video || !strcmp(argv[2],"local-call");
    if(!standalone && strcmp(argv[2],"normal")) return 1;
    bool had_video=false;
    long idle_since=0, no_frame_since=0;
    bool approved=false, proving=false;
    struct utsname sys;
    if(uname(&sys) || strcmp(sys.release,"4.9.190-perf-lindalab") || geteuid()!=0) return 1;
    init_video();
    if(fcntl(0,F_SETFL,O_NONBLOCK)<0 || fcntl(1,F_SETFL,O_NONBLOCK)<0) return 14;
    unsigned have=0,want=1;
    long alive=ms(),last=0;
    for(;;) {
        long now=ms();
        if(now-alive>1800) break;
        struct pollfd p[]={{v,POLLPRI|((streaming && now*24>=next_tick)?POLLOUT:0),0},{0,POLLIN,0}};
        long left=next_tick-now*24;
        int wait_ms=streaming && left>0 && left<240 ? (int)((left+23)/24) : 10;
        if(poll(p,2,wait_ms)<0){if(errno==EINTR) continue;break;}
        if(p[1].revents&(POLLHUP|POLLERR|POLLNVAL)) break;
        if(p[0].revents&(POLLHUP|POLLNVAL)) break;
        if(!streaming && (p[0].revents&POLLERR) && !(p[0].revents&POLLPRI)) usleep(3000);
        if(p[0].revents&POLLPRI){event();if(disconnected) break;continue;}
        now=ms();
        if(streaming && now-progress>2000) break;
        if(streaming && now-progress>350){
            enabled=false;frames=0;began=now;mute_streams();
        }
        if(streaming && (p[0].revents&POLLOUT)){
            struct v4l2_buffer b={.type=OUTPUT,.memory=V4L2_MEMORY_MMAP};
            if(ioctl(v,VIDIOC_DQBUF,&b)==0){
                if(b.flags&V4L2_BUF_FLAG_ERROR) break;
                complete(b.index,now);
            } else if(errno!=EAGAIN) break;
        }
        if(standalone
#ifdef LINDA_AUDIO
           && local_video
#endif
        ) {
            if(!streaming || (sent && now-sent < 300)) no_frame_since=0;
            else if(!no_frame_since) no_frame_since=now;
            else if(now-no_frame_since > 10000) break;
            if(streaming) { had_video=true; idle_since=0; }
            else if(!idle_since) idle_since=now;
            else if(now-idle_since > (had_video?3500:30000)) break;
        }
#ifdef LINDA_AUDIO
        bool mic=approved && connected && !local_video && demand();
        if(mic!=host_mic){
            host_mic=mic;
            if(mic && ++mic_generation==0) mic_generation=1;
            last=0;
        }
        bool audio_idle=!mic || (enabled && (!sent || now-sent>300));
#else
        bool mic=!local_video && enabled && demand();
        bool audio_idle=!mic || !sent || now-sent>300;
#endif
        if(a>=0 && (audio_idle || now-written>250)){
            ioctl(a,SNDRV_PCM_IOCTL_DROP);
            close(a);a=-1;heard=0;
        }
        if(p[1].revents&POLLIN){
            ssize_t n=read(0,input+have,want-have);
            if(n<=0) break;
            have+=n;
            if(have==1){
                if(input[0]=='V') want=5+FRAME;
                else if(!local_video && input[0]=='A') want=5+BLOCK;
#ifdef LINDA_AUDIO
                else if(!local_video && input[0]=='M') want=5+BLOCK;
#endif
                else if(input[0]!='S' && input[0]!='H' && input[0]!='K') break;
            }
            if(have==want) {
                if(input[0]=='H') {
                    if(!heartbeat(3,1,&approved,&proving)) break;
                    alive=ms();
                } else if(input[0]=='K'){
                    if(!proving || !connected || write(3,"K",1)!=1) break;
                } else if(approved) media(now,want==1?0:want-5,mic);
                have=0;want=1;
            }
        }
        if(now-last>=100) {
#ifdef LINDA_AUDIO
            if(dprintf(1,"%d %u %d %d %d %u\n",approved && connected,approved && enabled?generation:0,mic,
               sent && now-sent<300,heard && now-heard<200,mic?mic_generation:0)<0) break;
#else
            if(dprintf(1,"%d %u %d %d %d\n",approved && connected,approved && enabled?generation:0,mic,
               sent && now-sent<300,heard && now-heard<200)<0) break;
#endif
            last=now;
        }
    }
    reset();close(v);
    return 0;
}
#else
int main(void) {
    assert(fixed.dwFrameInterval==416667 && fixed.dwMaxPayloadTransferSize==512);
    unsigned state;
    for(unsigned i=0;i<65536;i++){
        struct usb_ctrlrequest q={.bRequestType=0xa1,.bRequest=UVC_GET_CUR,.wIndex=1,.wValue=256,.wLength=i};
        struct uvc_request_data r=reply(q,&state);
        assert(r.length==(int)(i<26?i:26) && !state);
        assert(valid_commit(r)==(i>=26));
        if(i>=26) {
            uint32_t old=666666;
            memcpy(r.data+4,&old,4);
            assert(!valid_commit(r));
        }
        q.bRequestType=0x21;q.bRequest=UVC_SET_CUR;q.wValue=512;
        r=reply(q,&state);assert((state==2)==(i==26));
        q.wIndex=0;assert(reply(q,&state).length<0 && !state);
    }
    unsigned char b[FRAME];black(b);
    for(int i=0;i<FRAME;i++) assert(b[i]==(i%2?128:16));
    struct snd_pcm_hw_params p=params();
    assert(p.intervals[SNDRV_PCM_HW_PARAM_RATE-SNDRV_PCM_HW_PARAM_FIRST_INTERVAL].min==48000);
    assert(p.intervals[SNDRV_PCM_HW_PARAM_CHANNELS-SNDRV_PCM_HW_PARAM_FIRST_INTERVAL].max==1);
    puts("UVC setup lengths, invalid interface, commit, black YUY2 and PCM constraints OK");
}
#endif
