"""Exercise the actual driver C functions on synthetic buffers with mock hardware."""
import subprocess
import tempfile
from pathlib import Path


def fragment(file, start, end):
    text = Path(file).read_text()
    i = text.index(start)
    return text[i:text.index(end, i)]


common = r"""
#include <assert.h>
#include <errno.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
typedef uint8_t u8;
typedef uint16_t u16, kal_uint16;
#define ARRAY_SIZE(x) (sizeof(x)/sizeof((x)[0]))
#define FIFO_START_ADDR 512
#define MUSB_FIFOSZ_DPB 16
#define MUSB_BUF_DOUBLE 2
#define USB_ENDPOINT_XFER_BULK 2
#define USB_ENDPOINT_XFER_ISOC 1
#define __iomem
struct musb_ep {u16 fifo_slots, fifo_size; int fifo_mode,type,is_in;};
struct musb_hw_ep {struct musb_ep ep_in,ep_out;};
struct musb {void *mregs; unsigned fifo_size; struct musb_hw_ep endpoints[9];};
static unsigned writes,addr,db;
#define check_musb_dbuffer_avail(m,e) ((e)->type == USB_ENDPOINT_XFER_BULK)
#define is_saving_mode() 0
#define is_db_ok(m,e) 0
#define musb_write_txfifosz(m,s) do {(void)(m);db=(s);writes++;}while(0)
#define musb_write_rxfifosz musb_write_txfifosz
#define musb_write_txfifoadd(m,a) do {addr=(a);writes++;}while(0)
#define musb_write_rxfifoadd musb_write_txfifoadd
#define UVC_STREAM_EOH 128
#define UVC_STREAM_EOF 2
#define UVC_STREAM_FID 1
#define UVC_BUF_STATE_DONE 1
#define min(a,b) ((a)<(b)?(a):(b))
#define min_t(t,a,b) min((t)(a),(t)(b))
struct uvc_video_queue {unsigned buf_used;};
struct uvc_video {struct uvc_video_queue queue; unsigned req_size,fid;};
struct uvc_buffer {unsigned bytesused;void *mem;int state;};
struct usb_request {void *buf;unsigned length;int status;void *context;};
struct usb_ep {int unused;};
static int done,periods,queued;
#define uvcg_queue_next_buffer(q,b) (++done)
struct snd_pcm_substream {int unused;};
struct snd_uac2_chip {int unused;};
struct uac2_rtd_params {bool ep_enabled;void *dma_area;unsigned period_size,dma_bytes,hw_ptr;
struct snd_pcm_substream *ss;struct snd_uac2_chip *uac2;};
struct uac2_req {struct uac2_rtd_params *pp;};
#define READ_ONCE(v) (v)
#define pr_debug(...) ((void)0)
#define rcu_read_lock() ((void)0)
#define rcu_read_unlock() ((void)0)
#define spin_lock_irqsave(l,f) ((f)=0)
#define spin_unlock_irqrestore(l,f) ((void)(f))
#define snd_pcm_period_elapsed(ss) (++periods)
#define linda_queue(d,e,r) (++queued,0)
#define dev_err(...) ((void)uac2)
"""
folder = "drivers/usb/gadget/function/"
video = folder + "uvc_video.c"
functions = [
    fragment("drivers/misc/mediatek/usb20/musb_gadget.c", "static int fifo_setup(", "/* ---"),
    fragment(video, "static int\nuvc_video_encode_header", "static void\nuvc_video_encode_bulk"),
    fragment(video, "static void\nuvc_video_encode_isoc", "/* ---"),
    fragment(folder + "f_uac2.c", "static void\nagdev_iso_complete", "static void\nagdev_done"),
    fragment("drivers/misc/mediatek/imgsensor/src/common/v1/ov_ov02b_v/ov_ov02b_v_Sensor.c",
             "static bool depth_module_v", "static kal_uint32 get_imgsensor_id")
]
test = r"""
#define CONFIG_MTK_MUSB_QMU_SUPPORT 1
#define TXQ 0
#define RXQ 1
static int stopped, direction;
#define musb_is_qmu_stop(ep,rx) (direction=(rx),stopped)
static int release_bank(struct musb_ep *musb_ep) {
    int status=0;
""" + fragment("drivers/misc/mediatek/usb20/musb_gadget.c",
               "/* QUE_STOP is a request.", "schedule_work(") + r"""
    return status;
}
static void check_fifo(void) {
    struct musb m={.fifo_size=8192};
    struct musb_ep *ep[16];
    for(int i=0;i<16;++i){
        ep[i]=(i%2)?&m.endpoints[i/2+1].ep_out:&m.endpoints[i/2+1].ep_in;
        *ep[i]=(struct musb_ep){0,512,2,i<2?2:1,!(i%2)};
    }
    for(int i=0;i<3;i++) assert(!fifo_setup(&m,ep[i]));
    unsigned reserved=ep[0]->fifo_slots|ep[1]->fifo_slots|ep[2]->fifo_slots;
    assert(reserved==62 && ep[0]->fifo_slots==6 && ep[1]->fifo_slots==24);
    for(int i=0;i<10000;i++){
        assert(fifo_setup(&m,ep[4])==0 && db==6 && addr==384);
        assert(fifo_setup(&m,ep[6])==0 && addr==448);
        assert(!(ep[6]->fifo_slots & (reserved|ep[4]->fifo_slots)));
        assert(fifo_setup(&m,ep[6])==-EBUSY);
        stopped=0;
        assert(release_bank(ep[4])==-EBUSY && direction==TXQ);
        assert(fifo_setup(&m,ep[4])==-EBUSY);
        stopped=1;
        assert(!release_bank(ep[4]));
        assert(!fifo_setup(&m,ep[4]) && addr==384);
        ep[6]->fifo_slots=ep[4]->fifo_slots=0;
    }
    for(int i=3;i<13;++i) assert(!fifo_setup(&m,ep[i]));
    unsigned before=writes;
    assert(fifo_setup(&m,ep[13])==-ENOSPC && before==writes && !ep[13]->fifo_slots);
    ep[13]->fifo_size=1024;
    assert(fifo_setup(&m,ep[13])==-EINVAL && before==writes);
    puts("FIFO: 10000 dual streams, persistent simulated ADB IN/OUT, reuse and exhaustion passed");
}
static void check_video(void){
    static u8 frame[320*240*2], packet[512];
    struct uvc_video video={.req_size=512};
    struct usb_request req={.buf=packet};
    for(unsigned i=0;i<sizeof(frame);++i) frame[i]=(i*37)^i;
    for(unsigned n=0;n<300;n++){
        struct uvc_buffer buf={sizeof(frame),frame,0};
        unsigned pos=0,packets=0;
        while(pos<sizeof(frame)){
            uvc_video_encode_isoc(&req,&video,&buf);
            assert(req.length>2 && req.length<=512 && packet[0]==2);
            assert((packet[1]&129)==(128|(n&1)));
            assert(!memcmp(packet+2,frame+pos,req.length-2));
            pos+=req.length-2;
            assert(!!(packet[1]&2)==(pos==sizeof(frame)));
            packets++;
        }
        assert(buf.state==1 && done==n+1 && packets==302 && packets*24<8000);
    }
    puts("UVC: 300 synthetic YUY2 frames at 320x240, byte content, EOF, FID and packet budget passed");
}
static void check_audio(void){
    u8 ring[960], audio[96],zero[96]={0};
    struct snd_pcm_substream ss={0};
    struct uac2_rtd_params p={true,ring,192,sizeof(ring),932,&ss,NULL};
    struct uac2_req ur={&p};
    struct usb_request r={audio,96,0,&ur};
    for(unsigned i=0;i<sizeof(ring);++i) ring[i]=i%253;
    for(unsigned i=0;i<10000;++i){
        unsigned pos=p.hw_ptr;
        agdev_iso_complete(NULL,&r);
        for(unsigned j=0;j<96;++j) assert(audio[j]==ring[(pos+j)%sizeof(ring)]);
    }
    assert(periods==5000 && queued==10000);
    p.ss=NULL;
    agdev_iso_complete(NULL,&r);
    assert(!memcmp(audio,zero,96));
    p.ss=&ss;p.dma_area=NULL;memset(audio,55,96);
    agdev_iso_complete(NULL,&r);
    assert(!memcmp(audio,zero,96));
    r.status=-ESHUTDOWN;agdev_iso_complete(NULL,&r);
    r.status=0;p.ep_enabled=false;agdev_iso_complete(NULL,&r);
    assert(queued==10002);
    puts("UAC2: 10000 synthetic PCM packets, wrap, silence and shutdown passed");
}
int main(void){
    check_fifo();check_video();check_audio();
    assert(depth_module_v(7,0,4) && depth_module_v(0,7,4));
    assert(!depth_module_v(7,7,0x94) && !depth_module_v(0,0,4));
    puts("OV02B V: four synthetic OTP cases passed");
    return 0;
}
"""
with tempfile.TemporaryDirectory() as d:
    binary = Path(d, "test")
    subprocess.run(["cc", "-std=gnu11", "-Wall", "-Werror", "-fno-omit-frame-pointer",
                    "-fsanitize=address,undefined", "-fno-sanitize-recover=all",
                    "-no-pie", "-x", "c", "-", "-o", binary],
                   input=common + "\n".join(functions) + test, text=True, check=True)
    subprocess.run([binary], check=True)
