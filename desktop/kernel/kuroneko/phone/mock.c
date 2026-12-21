// Feed the production handlers. No configfs, camera, audio hardware or USB device.
#define main unused_pump
#define ioctl fake_ioctl
#include "uvc.c"
#undef main
#include <stdarg.h>
static struct v4l2_event request;
static unsigned char buffers[NBUF][FRAME];
static int running, writes;
static int stage, blocks, fault;
int fake_ioctl(int fd,unsigned long code,...) {
    void *p=NULL;
    if(code!=SNDRV_PCM_IOCTL_DROP && code!=SNDRV_PCM_IOCTL_PREPARE){
        va_list ap;va_start(ap,code);p=va_arg(ap,void*);va_end(ap);
    }
    assert(fd==-1 || fd==99999);
    switch(code){
    case VIDIOC_DQEVENT: memcpy(p,&request,sizeof(request));break;
    case VIDIOC_QBUF: assert(((struct v4l2_buffer*)p)->bytesused==FRAME);break;
    case VIDIOC_STREAMON: assert(!running);running=1;break;
    case VIDIOC_STREAMOFF: assert(running);running=0;break;
    case UVCIOC_SEND_RESPONSE: assert(((struct uvc_request_data*)p)->length==26);break;
    case SNDRV_PCM_IOCTL_HW_PARAMS: stage=1;break;
    case SNDRV_PCM_IOCTL_SW_PARAMS: {
        struct snd_pcm_sw_params *s=p;
        assert(stage==1 && s->period_step==1 && s->avail_min==480);
        assert(s->start_threshold==1440 && s->stop_threshold==1920);
        if(fault==5) return -1;
        stage=2;break;
    }
    case SNDRV_PCM_IOCTL_PREPARE: assert(stage==2);stage=3;blocks=0;break;
    case SNDRV_PCM_IOCTL_WRITEI_FRAMES: {
        struct snd_xferi *x=p;assert(stage==3 && x->frames==480);
        if(fault==2){errno=EAGAIN;return -1;}
        if(fault==3){x->result=240;break;}
        assert(!fault);
        x->result=480;writes++;blocks++;break;
    }
    case SNDRV_PCM_IOCTL_STATUS: {
        struct snd_pcm_status *s=p;
        s->state=blocks<3?SNDRV_PCM_STATE_PREPARED:SNDRV_PCM_STATE_RUNNING;
        if(fault==4) s->state=SNDRV_PCM_STATE_XRUN;
        s->hw_ptr=blocks<3?0:480;
        s->avail=fault==1?479:1920-(blocks*480)+s->hw_ptr;break;
    }
    case SNDRV_PCM_IOCTL_DROP:break;
    default:assert(0);
    }
    return 0;
}
static void emit(unsigned type,struct uvc_event ev) {
    request.type=type;
    memcpy(request.u.data,&ev,sizeof(ev));event();
}
static void handshake(void) {
    int c[2],app[2];
    bool ok=false,requested=false;
    char buf[6];
    assert(!socketpair(AF_UNIX,SOCK_STREAM,0,c) && !pipe(app));
    assert(heartbeat(c[0],app[1],&ok,&requested) && !ok && !requested);
    assert(read(c[1],buf,1)==1 && buf[0]=='W');
    connected=true;
    assert(write(c[1],"J",1)==1 && heartbeat(c[0],app[1],&ok,&requested));
    assert(!ok && requested && read(app[0],buf,6)==6 && !memcmp(buf,"PROVE\n",6));
    assert(read(c[1],buf,1)==1 && buf[0]=='C');
    assert(heartbeat(c[0],app[1],&ok,&requested) && !ok);
    assert(write(c[1],"J",1)==1 && !heartbeat(c[0],app[1],&ok,&requested) && !ok);
    assert(write(c[1],"A",1)==1 && heartbeat(c[0],app[1],&ok,&requested) && ok);
    connected=false;
    close(c[0]);close(c[1]);close(app[0]);close(app[1]);
}
int main(void) {
    handshake();
    for(int j=0;j<NBUF;j++)buf[j]=buffers[j];
    emit(UVC_EVENT_CONNECT,(struct uvc_event){.speed=USB_SPEED_HIGH});
    assert(connected && !enabled);
    struct uvc_event ctl={.req={.bRequestType=0x21,.bRequest=UVC_SET_CUR,.wIndex=1,.wValue=512,.wLength=26}};
    struct uvc_event d={.data={.length=26}};
    memcpy(d.data.data,&fixed,26);
    for(unsigned i=0;i<1000;i++){
        emit(UVC_EVENT_SETUP,ctl);emit(UVC_EVENT_DATA,d);
        assert(committed && !enabled);
        emit(UVC_EVENT_STREAMON,(struct uvc_event){0});
        for(int j=0;j<12;j++)complete(j%NBUF,began+j*1000/24);
        assert(!enabled);
        if(i%2==0){
            for(int j=12;j<30;j++)complete(j%NBUF,began+j*1000/24);
            assert(enabled && !sent);
            assert(next_tick==began*24+30000);
            uint32_t stale=generation-1;memcpy(input+1,&stale,4);input[0]='V';
            media(progress,FRAME,false);assert(!fresh);
            memset(input+5,73,FRAME);memcpy(input+1,&generation,4);
            media(progress,FRAME,false);assert(fresh);
            complete(0,progress+10);assert(!sent && buf[0][0]==73);
            complete(1,progress+42);complete(2,progress+42);complete(0,progress+42);
            assert(sent && !heard);
            a=99999;fault=5;assert(!pcm_prepare(a) && stage==1);
            fault=0;assert(pcm_prepare(a));
            input[0]='A';media(progress,BLOCK,false);assert(!heard && !blocks);
            for(int j=1;j<=3;j++){media(progress,BLOCK,true);assert(!heard && blocks==j);}
            fault=1;media(progress,BLOCK,true);assert(heard && blocks==3 && a>=0);
            fault=2;media(progress,BLOCK,true);assert(heard && blocks==3 && a>=0);
            fault=0;media(progress,BLOCK,true);assert(heard && blocks==4);
            if(i%6){
                fault=i%6==2?3:4;media(progress,BLOCK,true);assert(a<0 && !heard);
            }
            input[0]='S';media(progress,0,false);assert(!heard && !sent && !fresh);
            complete(1,progress+42);assert(buf[1][0]==16 && buf[1][1]==128);
        }
        emit(UVC_EVENT_STREAMOFF,(struct uvc_event){0});
        assert(!enabled && !running && !streaming && !heard && !sent);
    }
    emit(UVC_EVENT_DISCONNECT,(struct uvc_event){0});
    assert(!connected && !committed && writes==2000);
    puts("1000 simulated USB sessions: probes, stale IDs, fresh video, PCM demand/progress, stop and disconnect OK");
}
