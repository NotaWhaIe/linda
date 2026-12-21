from pathlib import Path
import subprocess as sp
import tempfile
d=Path('drivers/usb/gadget/function')
v=(d/'uvc_video.c').read_text()
a=(d/'f_uac2.c').read_text()
h=(d/'linda_drain.h').read_text()
h='\n'.join(x for x in h.splitlines() if not x.startswith('#include'))
def frag(s,start,end):
    i=s.index(start)
    return s[i:s.index(end,i)]
assert v.count('linda_queue(')==2 and a.count('linda_queue(')==2
assert v.index('video->stopping = true;') < v.index('usb_ep_dequeue(') < v.index('linda_wait(') < v.index('uvc_video_free_requests(video);',v.index('linda_wait('))
assert a.index('linda_wait(') < a.index('usb_ep_free_request(ep,') if 'usb_ep_free_request(ep,' in a else a.index('linda_wait(')<a.index('usb_ep_free_request(agdev->in_ep,')
code=r'''
#include <pthread.h>
#include <stdint.h>
#include <stdbool.h>
#include <stdatomic.h>
#include <errno.h>
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <sched.h>
#define spinlock_t pthread_mutex_t
#define spin_lock_init(l) assert(!pthread_mutex_init(l,NULL))
#define spin_lock_irqsave(l,f) do {(f)=0;assert(!pthread_mutex_lock(l));}while(0)
#define spin_unlock_irqrestore(l,f) do {(void)(f);assert(!pthread_mutex_unlock(l));}while(0)
#define WARN_ON_ONCE(x) ((x)?(assert(0),1):0)
#define wait_queue_head_t int
#define init_waitqueue_head(q) (*(q)=0)
#define wake_up_all(q) ((void)(q))
static atomic_int blocked, finished;
#define wait_event(q,p) do {while(!(p)){atomic_store(&blocked,1); sched_yield();}}while(0)
#define GFP_ATOMIC 0
#define READ_ONCE(v) (v)
#define WRITE_ONCE(v,t) ((v)=(t))
#define printk(...) ((void)0)
#define pr_debug(...) ((void)0)
#define dev_err(...) ((void)0)
#define rcu_read_lock() ((void)0)
#define rcu_read_unlock() ((void)0)
#define snd_pcm_period_elapsed(s) ((void)0)
struct usb_ep {int fail;};
struct usb_request {void *context,*buf;int status,list;unsigned length;};
static int submitted;
static int usb_ep_queue(struct usb_ep *e,struct usb_request *r,int flags) {
    if(e->fail)return -ESHUTDOWN;
    submitted++;return 0;
}
static int usb_ep_disable(struct usb_ep *e){e->fail=1;return 0;}
#define usb_ep_set_halt(e) ((void)0)
''' + h + r'''
struct uvc_buffer {int field;};
struct uvc_video_queue {spinlock_t irqlock;};
struct uvc_video {struct linda_drain drain;struct uvc_video_queue queue;bool stopping;
    int req_free;spinlock_t req_lock;void (*encode)(struct usb_request*,struct uvc_video*,struct uvc_buffer*);};
static struct uvc_buffer mock_buffer;
#define min_t(t,a,b) ((t)(a)<(t)(b)?(t)(a):(t)(b))
#define uvcg_queue_head(q) (&mock_buffer)
#define uvcg_queue_cancel(q,i) ((void)0)
#define list_add_tail(n,l) (++*(l))
static void encode(struct usb_request *r,struct uvc_video *v,struct uvc_buffer *b){}
struct snd_pcm_substream {int x;};
struct snd_uac2_chip {int x;};
static bool host_capture;
struct uac2_rtd_params {bool ep_enabled;void *dma_area;unsigned period_size,dma_bytes,hw_ptr;
struct snd_pcm_substream *ss;struct snd_uac2_chip *uac2;spinlock_t lock;struct linda_drain drain;};
struct uac2_req {struct uac2_rtd_params *pp;};
''' + frag(v,'static void\nuvc_video_finish','static int\nuvc_video_free_requests') + frag(a,'static void\nagdev_iso_complete','static int\nuac2_pcm_trigger') + frag(a,'static void free_ep','static void set_ep_max_packet_size') + r'''
static void *stop(void *p){
    linda_wait(p);atomic_store(&finished,1);return NULL;
}
static void race(int video,int requeue,int failed){
    struct uvc_video v={.encode=encode};
    struct uac2_rtd_params a={.ep_enabled=true};
    struct uac2_req ur={&a};
    struct usb_ep ep={0};
    char pcm[96];
    struct usb_request r={.context=video?(void*)&v:(void*)&ur,.buf=pcm,.length=96};
    struct linda_drain *d=video?&v.drain:&a.drain;
    void (*cb)(struct usb_ep*,struct usb_request*)=video?uvc_video_complete:agdev_done;
    pthread_t t;
    spin_lock_init(&v.queue.irqlock);spin_lock_init(&v.req_lock);spin_lock_init(&a.lock);
    linda_init(d);submitted=0;
    ep.fail=1;
    assert(linda_queue(d,&ep,&r)==-ESHUTDOWN && linda_idle(d));
    ep.fail=0;
    assert(!linda_queue(d,&ep,&r));
    if(requeue){
        ep.fail=failed; cb(&ep,&r);
        if(failed){assert(linda_idle(d));goto done;}
        assert(submitted==2 && !linda_idle(d));
    }
    /* The UDC already unlinked the request. No completion from dequeue/disable. */
    if(video){v.stopping=true;}else{free_ep(&a,&ep);}
    assert(!linda_idle(d));
    blocked=finished=0;
    assert(!pthread_create(&t,NULL,stop,d));
    while(!blocked && !finished)sched_yield();
    assert(blocked && !finished);
    cb(&ep,&r);
    pthread_join(t,NULL);
    assert(finished && linda_idle(d) && submitted==1+requeue);
done:
    pthread_mutex_destroy(&d->lock);pthread_mutex_destroy(&v.queue.irqlock);
    pthread_mutex_destroy(&v.req_lock);pthread_mutex_destroy(&a.lock);
}
int main(void){
    for(int i=0;i<500;i++)for(int v=0;v<2;v++){race(v,0,0);race(v,1,0);race(v,1,1);}
    puts("PASS 2000 delayed completions + 1000 requeue failures, UVC/UAC2. Mock UDC, userspace wait loop, ASan/UBSan.");
}
'''
with tempfile.TemporaryDirectory() as td:
    binary=Path(td)/'overlap'
    sp.run(['gcc','-O1','-g','-Werror','-pthread','-fsanitize=address,undefined','-fno-sanitize-recover=all','-no-pie','-x','c','-','-o',binary],input=code,text=True,check=True)
    sp.run([binary],timeout=45,check=True)
