"""Host-only lifetime tests. Compile driver functions against a deterministic fake UDC/V4L2."""
from pathlib import Path
import tempfile
import subprocess as sp

usb = Path("drivers/usb/gadget")
mus = Path("drivers/misc/mediatek/usb20")
fu = (usb/"function/f_uvc.c").read_text()
vv = (usb/"function/uvc_v4l2.c").read_text()
ep = (mus/"musb_gadget_ep0.c").read_text()
gg = (mus/"musb_gadget.c").read_text()
cc = (usb/"composite.c").read_text()
udc = (usb/"udc/core.c").read_text()
cfg = (usb/"configfs.c").read_text()
unbind = cfg[cfg.index('static void configfs_composite_unbind('):]
assert unbind.index('gi->unbind = 1') < unbind.index('synchronize_rcu();') < unbind.index('purge_configs_funcs(gi);')
assert 'linda_reset_deactivations(cdev);' in cc[cc.index("void composite_dev_cleanup("):]

def function(text, name):
    """Include definitions only. All selected functions have unindented closing braces."""
    pos = text.index(name+"(")
    if name.startswith(("usb_gadget_","usb_function_","usb_add_")):
        pos = text.index("int "+name+"(")+4
    line = text.rfind("\n",0,pos)+1
    if line == pos:
        line = text.rfind("\n",0,line-1)+1
    return text[line:text.index("\n}",pos)+2]+"\n"

giveback = gg[gg.index("void musb_g_giveback("):gg.index("static void nuke")]
assert giveback.index("rcu_read_lock();") < giveback.index("list_del(") < giveback.index("spin_unlock(")
assert giveback.index("usb_gadget_giveback_request(") < giveback.index("rcu_read_unlock();")
for key in ("req","os_desc_req"):
    clean = cc[cc.index("void composite_dev_cleanup("):]
    assert clean.index("linda_musb_retire_ep0(cdev->gadget->ep0, cdev->"+key+")") < clean.index("kfree(cdev->"+key+"->buf)")
assert "uvc->vdev.release = uvc_node_release;" in fu and "kref_init(&uvc->refs);" in fu
assert ".unlocked_ioctl" in vv and "= uvc_ioctl," in vv
assert "uvc->published" in function(fu,"uvc_function_bind")
assert "uvc->detached" in function(vv,"uvc_v4l2_mmap")
assert "POLLERR | POLLHUP" in function(vv,"uvc_v4l2_poll")

pre = r"""
#include <assert.h>
#include <errno.h>
#include <stdint.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <stddef.h>
#include <pthread.h>
#include <stdatomic.h>
#include <fcntl.h>
#include <sched.h>
#define __iomem
#define GFP_KERNEL 0
#define GFP_ATOMIC 0
#define USB_DIR_IN 128
#define USB_TYPE_CLASS 32
#define USB_TYPE_MASK 96
#define UVC_MAX_REQUEST_SIZE 64
#define UVC_EVENT_DATA 5
#define UVC_EVENT_SETUP 4
#define VIDIOC_DQEVENT 12
#define VFL_DIR_TX 1
#define VFL_TYPE_GRABBER 1
#define le16_to_cpu(x) (x)
#define min_t(t,x,y) ((t)(x)<(t)(y)?(t)(x):(t)(y))
#define READ_ONCE(v) __atomic_load_n(&(v),__ATOMIC_ACQUIRE)
#define WRITE_ONCE(v,n) __atomic_store_n(&(v),n,__ATOMIC_RELEASE)
#define container_of(p,t,m) ((t*)((char*)(p)-offsetof(t,m)))
#define kzalloc(n,g) calloc(1,n)
#define kfree(p) free(p)
#define strlcpy(d,s,n) snprintf(d,n,"%s",s)
#define DBG(...) ((void)0)
#define INFO(...) ((void)0)
#define mutex_lock(l) assert(!pthread_mutex_lock(l))
#define mutex_unlock(l) assert(!pthread_mutex_unlock(l))
#define spin_lock_irqsave(l,flags) do { (flags)=0;mutex_lock(l); } while(0)
#define spin_unlock_irqrestore(l,flags) do { (void)(flags);mutex_unlock(l); } while(0)
#define spin_lock_irq(l) mutex_lock(l)
#define spin_unlock_irq(l) mutex_unlock(l)
#define spin_lock(l) mutex_lock(l)
#define spin_unlock(l) mutex_unlock(l)
#define MUSB_EP0_STAGE_RX 1
#define MUSB_EP0_STAGE_TX 2
#define MUSB_EP0_STAGE_ACKWAIT 3
#define MUSB_EP0_STAGE_STATUSIN 4
#define MUSB_CSR0 0
#define MUSB_CSR0_P_DATAEND 0
#define musb_ep_select(m,n) ((void)0)
#define musb_writew(...) ((void)0)
typedef unsigned gfp_t;
typedef uint64_t u64;
typedef uint16_t u16;
static atomic_ulong linda_setup_epoch=1;
#define atomic64_read(x) atomic_load(x)
#define musb_readw(a,b) 0
#define MUSB_EP0_STAGE_STATUSOUT 5
#define MUSB_CSR0_P_SENDSTALL 0
#define MUSB_EP0_STAGE_IDLE 0
static atomic_int irq_pause,irq_enter;
static int usb_rcu;
#define rcu_read_lock() assert(!pthread_rwlock_rdlock(&grace))
#define rcu_read_unlock() assert(!pthread_rwlock_unlock(&grace))
#define USB_REQ_SET_CONFIGURATION 9
#define USB_CONFIGURED 1
#define USB_UNCONFIGURED 0
#define musb_sync_with_bat(m,s) ((void)0)
struct usb_ctrlrequest;
struct usb_gadget_driver { int (*setup)(int *,const struct usb_ctrlrequest *); };
typedef uint32_t u32;
typedef uint8_t u8;
struct kref {atomic_int refs;};
static void kref_get(struct kref *r){assert(atomic_fetch_add(&r->refs,1)>0);}
static void kref_put(struct kref *r,void(*release)(struct kref *)){
    int old=atomic_fetch_sub(&r->refs,1);assert(old>0);if (old==1) release(r);
}
struct usb_request {
    unsigned length,actual;
    int status,zero;
    void *context,*buf;
    void (*complete)(struct usb_ep*,struct usb_request*);
};
struct musb_request {struct usb_request request;struct musb *musb;int list,tx;};
struct usb_ep {const void *ops;int address;};
struct musb_ep {struct usb_ep end_point;struct musb *musb;struct musb_request *req_list;int is_in;};
struct musb {pthread_mutex_t lock;int is_active,ep0_state,ackpend,softconnect,g;void *mregs;struct usb_gadget_driver *gadget_driver;struct musb_ep ep;struct {void *regs;} *control_ep;};
static int musb_g_ep0_ops;
#define to_musb_ep(e) container_of(e,struct musb_ep,end_point)
#define to_musb_request(r) container_of(r,struct musb_request,request)
#define next_ep0_request(m) ((m)->ep.req_list)
#define list_empty(p) (!*(p))
#define list_add_tail(n,p) (*(p)=container_of(n,struct musb_request,list))
static pthread_rwlock_t grace=PTHREAD_RWLOCK_INITIALIZER;
static atomic_int delay,paused,draining,returned;
static void synchronize_rcu(void) {
    atomic_store(&draining,1);
    assert(!pthread_rwlock_wrlock(&grace));assert(!pthread_rwlock_unlock(&grace));
}
static void musb_g_giveback(struct musb_ep *e,struct usb_request *r,int status){
    assert(e->req_list==to_musb_request(r));
    assert(!pthread_rwlock_rdlock(&grace));
    e->req_list=NULL;r->status=status;
    mutex_unlock(&e->musb->lock);
    if(delay){paused=1;while(delay)sched_yield();}
    r->complete(&e->end_point,r);
    mutex_lock(&e->musb->lock);
    assert(!pthread_rwlock_unlock(&grace));
}
static void musb_g_ep0_giveback(struct musb *m,struct usb_request *r){
    musb_g_giveback(&m->ep,r,0);
}
static void ep0_txstate(struct musb *m){
    struct usb_request *r=&m->ep.req_list->request;r->actual=r->length;musb_g_ep0_giveback(m,r);
}
struct usb_ctrlrequest {u8 bRequestType,bRequest;uint16_t wValue,wIndex,wLength;};
struct uvc_request_data {int length;u8 data[60];};
struct uvc_event {union {struct usb_ctrlrequest req;struct uvc_request_data data;};};
struct v4l2_event {unsigned type;union {u8 data[64];} u;};
struct v4l2_fh {int wait,navailable;struct video_device *vdev;};
struct video_device {
    struct uvc_device *uvc;
    void *v4l2_dev,*fops,*ioctl_ops,*lock;
    void (*release)(struct video_device*);
    int vfl_dir;char name[32];atomic_int refs;
};
struct file {struct video_device *vdev;struct v4l2_fh *private_data;int f_flags;};
struct uvc_video {pthread_mutex_t mutex;struct {int queue;} queue;};
struct uvc_file_handle {struct v4l2_fh vfh;struct uvc_video *device;};
struct f_uvc_opts {int refcnt;pthread_mutex_t lock;int func_inst;};
struct usb_gadget;
struct fake_ops { int (*pullup)(struct usb_gadget*,int); };
struct usb_gadget {struct fake_ops *ops;struct usb_ep *ep0;const char *name;int connected,deactivated;};
struct usb_composite_dev {struct usb_gadget *gadget;int deactivations;pthread_mutex_t lock;};
static int pullups;
static int refuse_pull;
static int pull(struct usb_gadget *g,int on) {
    if(refuse_pull)return -EIO;
    if(on)pullups++;return 0;
}
static struct fake_ops ops={pull};
#define trace_usb_gadget_activate(...) ((void)0)
#define trace_usb_gadget_deactivate(...) ((void)0)
#define trace_usb_gadget_connect(...) ((void)0)
#define trace_usb_gadget_disconnect(...) ((void)0)
#define WARN_ON(x) (x)
#define EXPORT_SYMBOL_GPL(x)
struct usb_configuration {struct usb_composite_dev *cdev;int fullspeed,highspeed,superspeed,superspeed_plus,functions;};
struct usb_function {struct usb_configuration *config;int *fi;
    int list,set_alt,disable,bind_deactivated,fs_descriptors,hs_descriptors,ss_descriptors,ssp_descriptors;
    int (*bind)(struct usb_configuration*,struct usb_function*);};
static int failbind(struct usb_configuration *c,struct usb_function *f){return -EIO;}
struct vm_area_struct {int pinned;};
typedef int poll_table;
#define POLLERR 8
#define POLLHUP 16
#define uvcg_queue_poll(q,f,w) 1
static atomic_int in_map,hold_map;
static int uvcg_queue_mmap(void *q,struct vm_area_struct *v){
    in_map=1;while(hold_map)sched_yield();v->pinned=1;return 0;
}
struct uvc_device {
    struct kref refs;bool published,detached;struct v4l2_fh *owner;
    struct video_device vdev;int v4l2_dev;struct usb_function func;struct uvc_video video;
    struct usb_request *control_req;void *control_buf;
    u64 setup_epoch;unsigned event_length;bool event_setup_out;pthread_mutex_t ctrl_lock;
    bool ctrl_busy,ctrl_out;unsigned ctrl_length;u32 setup_id,response_id,queued_id;
};
static int uvc_v4l2_fops,uvc_v4l2_ioctl_ops,register_fail,freed,stops,connects,disconnects,buffers,events;
static atomic_int event_wait,buffer_wait,buffer_error,signal_event;
static struct v4l2_event setup_event;
#define to_uvc(f) container_of(f,struct uvc_device,func)
#define to_uvc_file_handle(h) container_of(h,struct uvc_file_handle,vfh)
#define video_devdata(f) ((f)->vdev)
#define video_get_drvdata(v) ((v)->uvc)
#define video_set_drvdata(v,x) ((v)->uvc=(x))
static void v4l2_event_queue(struct video_device *v,struct v4l2_event *ev){
    assert(!v->uvc->detached);
    if(ev->type==UVC_EVENT_SETUP)setup_event=*ev;
    else {assert(ev->type==UVC_EVENT_DATA);events++;}
}
static int v4l2_event_dequeue(struct v4l2_fh *fh,struct v4l2_event *ev,int nb){
    assert(nb);if(!fh->navailable)return -ENOENT;
    *ev=setup_event;fh->navailable=0;return 0;
}
#define wait_event_interruptible(w,cond) ({event_wait=1;while(!(cond)||!signal_event)sched_yield();0;})
#define wake_up_all(w) do {signal_event=1;} while(0)
static int video_register_device(struct video_device *v,int t,int i){if(register_fail)return -EIO;v->refs=1;return 0;}
static void video_put(struct video_device *v){if(atomic_fetch_sub(&v->refs,1)==1)v->release(v);}
#define video_unregister_device(v) video_put(v)
#define v4l2_device_unregister(v) ((void)0)
#define v4l2_fh_init(h,v) ((h)->vdev=(v))
#define v4l2_fh_add(h) ((void)0)
#define v4l2_fh_del(h) ((void)0)
#define v4l2_fh_exit(h) ((void)0)
#define uvc_function_connect(u) do{assert(!(u)->detached);connects++;}while(0)
#define uvc_function_disconnect(u) do{assert(!(u)->detached);disconnects++;}while(0)
#define uvcg_video_enable(v,enable) do{assert(!(enable));stops++;}while(0)
#define uvcg_free_buffers(q) do{buffers++;}while(0)
#define uvcg_queue_cancel(q,d) ((void)0)
#define vb2_queue_error(q) do{buffer_error=1;}while(0)
#define usb_free_all_descriptors(f) ((void)0)
#define usb_ep_free_request(ep,r) do{assert(!(ep)->ops || !to_musb_ep(ep)->req_list || to_musb_ep(ep)->req_list!=to_musb_request(r));free(to_musb_request(r));freed++;}while(0)
#define usb_ep_dequeue(ep,r) assert(0)
#define usb_ep_set_halt(ep) 0
#define usb_ep_queue(e,r,g) musb_g_ep0_queue(e,r,g)
#define video_usercopy(f,c,a,fn) fn(f,c,(void*)a)
#define video_ioctl2(f,c,a) (-ENOTTY)
static int uvcg_dequeue_buffer(void *q,void *b,int nb) {
    struct uvc_video *v=container_of(q,struct uvc_video,queue);
    if(nb)return -EAGAIN;
    mutex_unlock(&v->mutex);buffer_wait=1;
    while(!buffer_error)sched_yield();
    mutex_lock(&v->mutex);return -EIO;
}
struct v4l2_buffer {int field;};
"""
pre=pre.replace("struct usb_request {","struct usb_ep;\nstruct usb_request {")
parts = [function(ep,n) for n in ('musb_ep0_submit','musb_ep0_stall','linda_musb_epoch','linda_musb_reply','linda_musb_retire_ep0')]
for name in ("usb_gadget_connect","usb_gadget_disconnect","usb_gadget_deactivate","usb_gadget_activate"):
    parts.append(function(udc,name))
parts.append("#undef list_add_tail\n#define list_add_tail(n,p) (*(n)=1)\n#define list_del(n) (*(n)=0)\n#define list_del_init(n) (*(n)=0)\n")
for name in ("usb_function_activate","usb_function_deactivate","usb_add_function","linda_reset_deactivations"):
    parts.append(function(cc,name))
parts.append(function(ep,"forward_to_driver").replace('__releases(musb->lock)','').replace('__acquires(musb->lock)',''))
for name in ("uvc_function_ep0_complete","uvc_function_setup","uvc_last_ref","uvc_node_release","uvc_register_video","uvc_free","uvc_unbind"):
    parts.append(function(fu,name))
for name in ("uvc_send_response","uvc_v4l2_dqbuf","uvc_v4l2_open","uvc_v4l2_release","uvc_dequeue_event","uvc_ioctl","uvc_v4l2_mmap","uvc_v4l2_poll"):
    parts.append(function(vv,name))
checks=r"""
static struct musb m;
static struct usb_gadget gadget;
static struct usb_composite_dev composite;
static struct usb_configuration config;
static struct f_uvc_opts opts;
static struct file file;
static struct uvc_device *start(int open_file){
    struct uvc_device *u=calloc(1,sizeof *u);
    u->refs.refs=1;u->func.config=&config;u->func.fi=&opts.func_inst;opts.refcnt++;
    assert(!pthread_mutex_init(&u->video.mutex,NULL));assert(!pthread_mutex_init(&u->ctrl_lock,NULL));
    u->control_buf=malloc(64);
    u->control_req=&((struct musb_request*)calloc(1,sizeof(struct musb_request)))->request;
    u->control_req->buf=u->control_buf;u->control_req->context=u;
    u->control_req->complete=uvc_function_ep0_complete;
    int ret=uvc_register_video(u);
    if(register_fail){assert(ret==-EIO && u->refs.refs==1);return u;}
    assert(!ret && u->published && u->refs.refs==2);
    if(open_file){
        file=(struct file){&u->vdev,NULL,O_NONBLOCK};
        u->vdev.refs++;assert(!uvc_v4l2_open(&file));
        struct file second={&u->vdev,NULL,O_NONBLOCK};
        assert(uvc_v4l2_open(&second)==-EBUSY);
    }
    return u;
}
static void release_file(struct file *fp) {
    struct video_device *v=fp->vdev;
    assert(!uvc_v4l2_release(fp));
    assert(v->refs>=1);
    video_put(v);
}
static void stop(struct uvc_device *u){
    uvc_unbind(&config,&u->func);
    uvc_free(&u->func);
}
static int send(struct uvc_device *u,int len){
    struct uvc_request_data reply={.length=len};
    mutex_lock(&u->video.mutex);
    int rc=uvc_send_response(u,&reply);
    mutex_unlock(&u->video.mutex);
    return rc;
}
static void setup(struct uvc_device *u,int in,int length){
    atomic_fetch_add(&linda_setup_epoch,1);
    m.ep0_state=length?(in?MUSB_EP0_STAGE_TX:MUSB_EP0_STAGE_RX):MUSB_EP0_STAGE_ACKWAIT;
    struct usb_ctrlrequest rq={.bRequestType=USB_TYPE_CLASS|(in?USB_DIR_IN:0),.wLength=length};
    assert(!uvc_function_setup(&u->func,&rq));file.private_data->navailable=1;
    struct v4l2_event event;
    mutex_lock(&u->video.mutex);
    assert(!uvc_ioctl(&file,VIDIOC_DQEVENT,(unsigned long)&event));
    mutex_unlock(&u->video.mutex);
    assert(!memcmp(event.u.data+sizeof(rq),"\0\0\0\0",4));
}
static void complete(unsigned len,int status){
    mutex_lock(&m.lock);assert(m.ep.req_list);
    m.ep.req_list->request.actual=len;
    musb_g_giveback(&m.ep,&m.ep.req_list->request,status);
    mutex_unlock(&m.lock);
}
static void *late(void *data){complete(26,0);return NULL;}
static void *drop(void *u){stop(u);returned=1;return NULL;}
static void *wait_dqevent(void *arg){
    struct uvc_device *u=arg;struct v4l2_event ev;
    mutex_lock(&u->video.mutex);
    assert(uvc_ioctl(&file,VIDIOC_DQEVENT,(unsigned long)&ev)==-ENODEV);
    mutex_unlock(&u->video.mutex);
    return NULL;
}
static void *wait_dqbuf(void *arg){
    struct uvc_device *u=arg;
    mutex_lock(&u->video.mutex);
    assert(uvc_v4l2_dqbuf(&file,NULL,NULL)==-EIO);
    mutex_unlock(&u->video.mutex);
    return NULL;
}
static void *close_worker(void *arg){release_file(arg);return NULL;}
static int fake_setup(int *dev,const struct usb_ctrlrequest *rq){
    irq_enter=1;while(irq_pause)sched_yield();return 17;
}
static void *irq(void *arg){
    struct usb_ctrlrequest rq={0};mutex_lock(&m.lock);
    assert(forward_to_driver(&m,&rq)==17);mutex_unlock(&m.lock);return NULL;
}
static void *barrier(void *arg){synchronize_rcu();returned=1;return NULL;}
static struct vm_area_struct mapped;
static void *map_worker(void *arg){
    assert(!uvc_v4l2_mmap(arg,&mapped));return NULL;
}
static void check_return(int scenario){
    struct usb_function f={.bind_deactivated=1,.set_alt=1,.disable=1};
    gadget.connected=gadget.deactivated=composite.deactivations=pullups=0;
    if(scenario==0)f.bind=failbind;
    if(scenario==1){gadget.connected=1;refuse_pull=1;}
    int rc=usb_add_function(&config,&f);
    refuse_pull=0;
    if(scenario<2){
        assert(rc==-EIO && f.list==0 && !f.config);
        if(scenario==1){assert(!composite.deactivations && !gadget.deactivated);return;}
    }else{
        assert(rc==0 && gadget.deactivated && composite.deactivations==1);
        assert(!usb_gadget_connect(&gadget) && gadget.connected && !pullups);
        if(scenario>=3){
            assert(!usb_function_activate(&f) && pullups==1);
            if(scenario==4)assert(!usb_function_deactivate(&f));
        }
        assert(!usb_gadget_disconnect(&gadget));
    }
    int before=pullups;
    linda_reset_deactivations(&composite);
    assert(!gadget.deactivated && !gadget.connected && !composite.deactivations && pullups==before);
    assert(!usb_gadget_connect(&gadget) && pullups==before+1);
    assert(!usb_gadget_disconnect(&gadget));
    pullups=0;
}
int main(void){
    pthread_t a,b;
    m.is_active=m.softconnect=1;m.ep.musb=&m;m.ep.end_point.ops=&musb_g_ep0_ops;
    m.control_ep=calloc(1,sizeof(*m.control_ep));gadget.ops=&ops;gadget.ep0=&m.ep.end_point;gadget.name="mock";
    composite.gadget=&gadget;config.cdev=&composite;
    pthread_mutex_init(&m.lock,NULL);pthread_mutex_init(&opts.lock,NULL);pthread_mutex_init(&composite.lock,NULL);
    struct usb_gadget_driver driver={fake_setup};
    for(int k=0;k<200;k++){
        struct uvc_device *u;
        register_fail=1;u=start(0);register_fail=0;
        free(u->control_buf);free(to_musb_request(u->control_req));uvc_free(&u->func);
        u=start(0);stop(u);
        u=start(1);int orig=events;
        assert(uvc_v4l2_poll(&file,NULL)==1);
        in_map=mapped.pinned=0;hold_map=1;
        assert(!pthread_create(&a,NULL,map_worker,&file));while(!in_map)sched_yield();
        stop(u);hold_map=0;pthread_join(a,NULL);
        assert(mapped.pinned && uvc_v4l2_mmap(&file,&mapped)==-ENODEV);
        assert(uvc_v4l2_poll(&file,NULL)==(POLLERR|POLLHUP));
        release_file(&file);
        for(int i=0;i<5;i++)check_return(i);
        u=start(1);
        setup(u,1,26);assert(!send(u,26)&&!u->ctrl_busy&&!m.ep.req_list&&events==orig);
        setup(u,0,0);assert(!send(u,0)&&!u->ctrl_busy&&!m.ep.req_list);orig=events;
        setup(u,0,26);m.ep0_state=MUSB_EP0_STAGE_ACKWAIT;
        assert(send(u,26)==-EINVAL && !m.ep.req_list&&!u->ctrl_busy);
        setup(u,0,26);assert(send(u,60)==-EINVAL);
        setup(u,0,26);assert(!send(u,26));complete(26,0);assert(events==++orig);
        setup(u,0,26);assert(!send(u,26));complete(12,0);assert(events==orig);
        setup(u,0,26);assert(!send(u,26));complete(26,-ESHUTDOWN);assert(events==orig);
        setup(u,0,26);assert(!send(u,26));
        struct usb_request foreign={0};assert(linda_musb_retire_ep0(gadget.ep0,&foreign));
        assert(m.ep.req_list && u->ctrl_busy);
        setup(u,1,26);assert(send(u,26)==-EBUSY);complete(26,0);assert(events==orig);
        setup(u,0,26);linda_setup_epoch++;assert(send(u,26)==-ESHUTDOWN&&!u->ctrl_busy&&!m.ep.req_list);
        setup(u,1,26);linda_setup_epoch++;assert(send(u,-1)==-ESHUTDOWN&&m.ep0_state==MUSB_EP0_STAGE_TX);
        setup(u,0,26);assert(!send(u,26));int old=disconnects;
        stop(u);assert(!m.ep.req_list&&events==orig);
        struct file previous=file;
        struct uvc_device *fresh=start(1);
        assert(uvc_ioctl(&previous,VIDIOC_DQEVENT,0)==-ENODEV);
        assert(uvc_v4l2_open(&previous)==-ENODEV);
        release_file(&previous);assert(disconnects==old);release_file(&file);stop(fresh);
        assert(disconnects==old+1);
        u=start(1);setup(u,0,26);assert(!send(u,26));
        draining=paused=returned=0;delay=1;
        assert(!pthread_create(&a,NULL,late,NULL));while(!paused)sched_yield();
        assert(!pthread_create(&b,NULL,drop,u));while(!draining)sched_yield();
        assert(!returned);delay=0;pthread_join(a,NULL);pthread_join(b,NULL);
        assert(returned && events==orig);release_file(&file);
        u=start(1);file.f_flags=0;event_wait=buffer_wait=signal_event=buffer_error=0;
        assert(!pthread_create(&a,NULL,wait_dqevent,u));
        assert(!pthread_create(&b,NULL,wait_dqbuf,u));
        while(!event_wait||!buffer_wait)sched_yield();
        stop(u);pthread_join(a,NULL);pthread_join(b,NULL);release_file(&file);
        u=start(1);int seen=stops;assert(!pthread_create(&a,NULL,close_worker,&file));
        stop(u);pthread_join(a,NULL);assert(stops==seen+1);
        u=start(0);struct video_device *v=&u->vdev;v->refs++;
        struct file pending={v,NULL,0};stop(u);
        assert(uvc_v4l2_open(&pending)==-ENODEV);video_put(v);
        assert(!opts.refcnt);
        for(int i=0;i<3;i++){
            composite.deactivations=i+1;gadget.deactivated=1;gadget.connected=i%2;
            linda_reset_deactivations(&composite);
            assert(!gadget.deactivated&&!gadget.connected&&!composite.deactivations&&!pullups);
        }
        m.gadget_driver=&driver;irq_enter=draining=returned=0;irq_pause=1;
        assert(!pthread_create(&a,NULL,irq,NULL));while(!irq_enter)sched_yield();
        mutex_lock(&m.lock);m.gadget_driver=NULL;mutex_unlock(&m.lock);
        assert(!pthread_create(&b,NULL,barrier,NULL));while(!draining)sched_yield();
        assert(!returned);irq_pause=0;pthread_join(a,NULL);pthread_join(b,NULL);assert(returned);
    }
    assert(freed==8*200 && buffers==6*200 && connects==6*200);
    free(m.control_ep);
    puts("PASS 200 cycles: EP0 inline, rejected ACKWAIT, delayed OUT, stale setup/data/stall, foreign request, tagged DQEVENT, setup grace; V4L2 failed registration, pending open, simultaneous close/unbind, old fd + new node, waiting DQEVENT and simulated VB2 wait; overlapping mmap, poll, 5 controller reconnect scenarios. ASan/UBSan.");
}
"""
with tempfile.TemporaryDirectory() as td:
    path=Path(td)/'lifetime'
    sp.run(["gcc","-O1","-g","-Werror","-pthread","-fsanitize=address,undefined","-fno-sanitize-recover=all","-no-pie","-x","c","-","-o",path],check=True,text=True,input=pre+"\n".join(parts)+checks)
    sp.run([path],check=True,timeout=45)
