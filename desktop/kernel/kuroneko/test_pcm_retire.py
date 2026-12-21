"""Run from the patched Linux tree. Real driver bodies, simulated ALSA/device plumbing."""
from pathlib import Path
import subprocess as sp
import tempfile
import re
import sys


def body(src, name):
    start = re.search(r'^(?:static\s+)?(?:int|void)\s+' + name + r'\([^;{]*\)\n{', src, re.M).start()
    return src[start:src.index('\n}', start)+2] + '\n'


audio = Path('drivers/usb/gadget/function/f_uac2.c').read_text()
core = Path('sound/core/init.c').read_text()
pcm = Path('sound/core/pcm.c').read_text()
bind = body(audio, 'afunc_bind')
assert bind.index('if (agdev->registered_once)') < bind.index('agdev->registered_once = true;') < bind.index('alsa_uac2_init(')
assert 'kref_init(&agdev->refs);' in audio
assert 'get_device(&card->card_dev)' in body(core,'snd_card_file_add')
assert 'put_device(&card->card_dev)' in body(core,'snd_card_file_remove')
reg = body(pcm,'snd_pcm_dev_register')
timer = reg[reg.index('if (!strcmp(pcm->card->driver'):reg.index('snd_pcm_timer_init(substream);')+len('snd_pcm_timer_init(substream);')]
assert reg.count('snd_pcm_timer_init(')==1

pre = r"""
#include <assert.h>
#include <stddef.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <errno.h>
#include <pthread.h>
#include <stdbool.h>
#include <string.h>
#include <sched.h>
#define container_of(p,t,m) ((t *)((char *)(p)-offsetof(t,m)))
#define READ_ONCE(x) __atomic_load_n(&(x),__ATOMIC_RELAXED)
#define WRITE_ONCE(x,v) __atomic_store_n(&(x),v,__ATOMIC_RELAXED)
#define spin_lock_irq(m) assert(!pthread_mutex_lock(m))
#define spin_unlock_irq(m) assert(!pthread_mutex_unlock(m))
#define spin_lock_irqsave(m,f) spin_lock_irq(m)
#define spin_unlock_irqrestore(m,f) spin_unlock_irq(m)
#define mutex_lock spin_lock_irq
#define mutex_unlock spin_unlock_irq
#define SNDRV_PCM_STREAM_PLAYBACK 0
#define SNDRV_PCM_TRIGGER_START 1
#define SNDRV_PCM_TRIGGER_RESUME 2
#define SNDRV_PCM_TRIGGER_STOP 3
#define SNDRV_PCM_TRIGGER_SUSPEND 4
#define SNDRV_PCM_FMTBIT_S16_LE 16
#define snd_pcm_hw_constraint_integer(...) ((void)0)
#define snd_pcm_substream_chip(s) ((s)->chip)
#define params_buffer_bytes(p) 256
#define params_period_bytes(p) 64
#define snd_pcm_set_ops(...) ((void)0)
#define snd_pcm_lib_preallocate_pages_for_all(...) ((void)0)
#define THIS_MODULE NULL
#define uac2_name "UAC2"
#define USB_XFERS 1
#define usb_ep_free_request(...) abort()
#define usb_free_all_descriptors(...) ((void)0)
#define platform_get_drvdata(p) ((p)->data)
#define platform_set_drvdata(p,v) ((p)->data=(v))
#define to_platform_device(d) container_of(d,struct platform_device,dev)
#define pdev_to_uac2(p) container_of(p,struct snd_uac2_chip,pdev)
#define uac2_to_agdev(p) container_of(p,struct audio_dev,uac2)
#define func_to_agdev(p) container_of(p,struct audio_dev,func)
struct kref {atomic_int n;};
struct device {atomic_int n;void (*release)(struct device *);};
struct platform_device {struct device dev;int id;char *name;struct snd_card *data;};
struct platform_driver {int (*probe)(struct platform_device *),(*remove)(struct platform_device *);struct {char *name;} driver;};
struct hw {int rate_min,rate_max,channels_min,channels_max,formats,period_bytes_min,periods_min;};
static struct hw uac2_pcm_hardware={.periods_min=4};
struct snd_pcm_runtime {struct hw hw;void *dma_area;int dma_bytes;};
struct snd_pcm_substream {struct snd_uac2_chip *chip;int stream;struct snd_pcm_runtime *runtime;struct snd_pcm_substream *next;};
struct snd_pcm_hw_params {int dummy;};
struct snd_pcm {char name[32],id[32];void *private_data;struct snd_card *card;struct {struct snd_pcm_substream *substream;} streams[2];};
struct snd_card {struct device card_dev,*dev;void *private_data;void (*private_free)(struct snd_card *);
    char driver[32],shortname[32],longname[64];struct snd_pcm *pcm;int shutdown;};
struct uac2_rtd_params {pthread_mutex_t lock;int hw_ptr,period_size,dma_bytes,max_psize;void *dma_area,*rbuf;
    struct snd_pcm_substream *ss;struct {void *req;} ureq[1];atomic_int drain;bool ep_enabled;struct snd_uac2_chip *uac2;};
struct snd_uac2_chip {struct platform_device pdev;struct platform_driver pdrv;struct snd_pcm *pcm;struct snd_card *card;struct uac2_rtd_params p_prm,c_prm;};
struct usb_configuration {int dummy;};
struct usb_function {void *fi;};
struct f_uac2_opts {int func_inst,p_chmask,c_chmask,refcnt;pthread_mutex_t lock;};
struct audio_dev {pthread_mutex_t dma_lock;struct kref refs;struct snd_uac2_chip uac2;struct usb_function func;bool detached;void *in_ep;};
static atomic_int created,freed,devices,released,cards,destroyed,gate,entered,periods,rcu_wait,allocs;
static int fail, timers;
static struct snd_card *partial;
static void wait_gate(void){entered=1;while(gate)sched_yield();}
static void kref_get(struct kref *r){assert(atomic_fetch_add(&r->n,1)>0);}
static void kref_put(struct kref *r,void (*fn)(struct kref *)){
    int n=atomic_fetch_sub(&r->n,1);assert(n>0);
    if(n==1){assert(!pthread_mutex_destroy(&container_of(r,struct audio_dev,refs)->uac2.p_prm.lock));assert(!pthread_mutex_destroy(&container_of(r,struct audio_dev,refs)->dma_lock));freed++;fn(r);}
}
#define kfree free
static void get_device(struct device *d){assert(atomic_fetch_add(&d->n,1)>0);}
static void put_device(struct device *d){int n=atomic_fetch_sub(&d->n,1);assert(n>0);if(n==1){released++;d->release(d);}}
static void card_release(struct device *d){
    struct snd_card *c=container_of(d,struct snd_card,card_dev);
    assert(c->shutdown && c->dev->n>0);free(c->pcm);destroyed++;
    c->private_free(c);assert(c->dev==d);free(c);
}
static int snd_card_new(struct device *d,int i,void *id,void *m,int size,struct snd_card **out){
    if(fail==4)return -ENOMEM;
    struct snd_card *c=*out=calloc(1,sizeof(*c));c->card_dev.n=1;c->card_dev.release=card_release;c->dev=d;cards++;devices++;return 0;
}
static int snd_pcm_new(struct snd_card *c,char *id,int i,int p,int cap,struct snd_pcm **out){
    assert(p==1&&!cap);if(fail==5)return -ENOMEM;
    *out=c->pcm=calloc(1,sizeof(struct snd_pcm));c->pcm->card=c;strcpy(c->pcm->id,id);return 0;
}
static void snd_pcm_timer_init(struct snd_pcm_substream *ss){timers++;}
static void register_timer(struct snd_pcm *pcm){
    struct snd_pcm_substream ss={0},*substream;
    pcm->streams[0].substream=&ss;
    for(int cidx=0;cidx<2;cidx++){
        if(!pcm->streams[cidx].substream)continue;
""" + timer + r"""
    }
    pcm->streams[0].substream=NULL;
}
static int snd_card_register(struct snd_card *c){
    int before=timers;register_timer(c->pcm);assert(timers==before);
    if(fail==7){partial=c;get_device(&c->card_dev);}
    return fail>=6?-EIO:0;
}
static int snd_card_disconnect(struct snd_card *c){assert(!c->shutdown);c->shutdown=1;return 0;}
static int platform_driver_register(struct platform_driver *drv){return fail==1?-EBUSY:0;}
static int platform_device_register(struct platform_device *p){
    p->dev.n=1;devices++;if(fail==2)return -EINVAL;
    if(fail!=3)pdev_to_uac2(p)->pdrv.probe(p);
    return 0;
}
static void platform_driver_unregister(struct platform_driver *d){
    struct snd_uac2_chip *u=container_of(d,struct snd_uac2_chip,pdrv);
    if(u->pdev.data)assert(!d->remove(&u->pdev));
}
static void platform_device_put(struct platform_device *p){put_device(&p->dev);}
static void platform_device_unregister(struct platform_device *p){assert(!p->data);platform_device_put(p);}
static int snd_pcm_lib_malloc_pages(struct snd_pcm_substream *s,int bytes){
    allocs++;free(s->runtime->dma_area);s->runtime->dma_area=NULL;
    if(gate==1) wait_gate();
    s->runtime->dma_bytes=bytes;s->runtime->dma_area=calloc(1,bytes);return 1;
}
static int snd_pcm_lib_free_pages(struct snd_pcm_substream *s){
    free(s->runtime->dma_area);s->runtime->dma_area=NULL;return 0;
}
static pthread_rwlock_t rcu=PTHREAD_RWLOCK_INITIALIZER;
#define rcu_read_lock() pthread_rwlock_rdlock(&rcu)
#define rcu_read_unlock() pthread_rwlock_unlock(&rcu)
static void synchronize_rcu(void){rcu_wait++;pthread_rwlock_wrlock(&rcu);pthread_rwlock_unlock(&rcu);}
struct usb_ep {int dummy;};
struct usb_request {int status;void *context,*buf;unsigned length;};
struct uac2_req {struct uac2_rtd_params *pp;};
#define min_t(t,a,b) ((a)<(b)?(a):(b))
#define pr_debug(...) ((void)0)
#define dev_err(...) abort()
#define linda_queue(...) 0
static void snd_pcm_period_elapsed(struct snd_pcm_substream *s){assert(s->runtime);periods++;if(gate==2)wait_gate();}
static void linda_put(atomic_int *d){assert(atomic_fetch_sub(d,1)==1);}
static void linda_wait(atomic_int *d){while(*d)sched_yield();}
static void free_ep(struct uac2_rtd_params *p,void *ep){WRITE_ONCE(p->ep_enabled,false);}
"""
parts = body(core,'snd_card_free_when_closed') + ''.join(body(audio,n) for n in """
agdev_iso_complete agdev_done uac2_pcm_open uac2_pcm_trigger uac2_quiesce_dma uac2_pcm_hw_params
uac2_pcm_hw_free uac2_prepare uac2_last_ref uac2_detach uac2_card_release
uac2_retire_card snd_uac2_probe snd_uac2_remove snd_uac2_release alsa_uac2_init
alsa_uac2_exit afunc_free afunc_unbind""".split())

checks = r"""
static struct audio_dev *make(void){
    struct audio_dev *a=calloc(1,sizeof(*a));created++;
    a->refs.n=1;
    struct f_uac2_opts *o=calloc(1,sizeof(*o));o->p_chmask=o->refcnt=1;
    assert(!pthread_mutex_init(&o->lock,NULL));
    assert(!pthread_mutex_init(&a->dma_lock,NULL));
    assert(!pthread_mutex_init(&a->uac2.p_prm.lock,NULL));
    a->func.fi=&o->func_inst;a->uac2.p_prm.max_psize=98;a->uac2.p_prm.uac2=&a->uac2;
    assert((alsa_uac2_init(a)<0)==!!fail);
    return a;
}
static void drop(struct audio_dev *a){
    struct f_uac2_opts *o=container_of(a->func.fi,struct f_uac2_opts,func_inst);
    afunc_free(&a->func);assert(o->refcnt==0);assert(!pthread_mutex_destroy(&o->lock));free(o);
}
static void *unbind(void *arg){
    struct audio_dev *a=arg;
    afunc_unbind(NULL,&a->func);
    assert(!a->uac2.card&&!a->uac2.pcm&&!a->uac2.pdev.data);
    assert(snd_uac2_probe(&a->uac2.pdev)==-ENODEV);
    drop(a);return NULL;
}
static void *replace_dma(void *s){assert(uac2_pcm_hw_params(s,NULL)==1);return NULL;}
static void *params(void *s){assert(uac2_pcm_hw_params(s,NULL)==-ENODEV);return NULL;}
static void *release_pages(void *s){assert(!uac2_pcm_hw_free(s));return NULL;}
static void *start(void *s){
    int e=uac2_pcm_trigger(s,1);assert(!e||e==-ENODEV);return NULL;
}
static void *last_close(void *dev){put_device(dev);return NULL;}
static void *callback(void *arg){
    unsigned char buf[64];struct uac2_req ur={arg};struct usb_request req={0,&ur,buf,sizeof(buf)};
    agdev_done(NULL,&req);return NULL;
}
static pthread_t launch(void *(*f)(void *),void *arg){
    pthread_t t;assert(!pthread_create(&t,NULL,f,arg));return t;
}
static void join(pthread_t t){assert(!pthread_join(t,NULL));}
static void balanced(void){assert(created==freed && devices==released && cards==destroyed);}
/* dup and mmap hold the same open file. Only final fput releases ALSA. */
struct held_file {int refs;struct device *card;struct snd_pcm_substream *ss;};
static void fput_mock(struct held_file *fp){
    assert(fp->refs>0);
    if(--fp->refs)return;
    if(fp->ss)assert(!uac2_pcm_hw_free(fp->ss));
    put_device(fp->card);
}
static void exercise(int mode){
    struct audio_dev *a=make();struct snd_card *c=a->uac2.card;
    struct snd_pcm_runtime r={0};struct snd_pcm_substream s={&a->uac2,0,&r};
    struct uac2_rtd_params *p=&a->uac2.p_prm;
    struct device *dev=&c->card_dev;
    if(mode==0){unbind(a);return;} /* synchronous private_free */
    get_device(dev); /* one card ref per open file */
    if(mode==1){pthread_t t=launch(last_close,dev);unbind(a);join(t);return;}
    if(mode==2){unbind(a);assert(c->shutdown);put_device(dev);return;} /* control only */
    assert(!uac2_pcm_open(&s)&&r.hw.rate_min==48000&&r.hw.channels_min==1&&r.hw.formats==16);
    assert(uac2_pcm_hw_params(&s,NULL)==1);assert(!uac2_prepare(&s));
    assert(!uac2_pcm_trigger(&s,1));
    if(mode==3){
        get_device(dev); /* control + PCM, dup and mapping delay PCM release */
        struct held_file file={1,dev,&s},control={1,dev,NULL};
        file.refs++; /* dup */
        file.refs++; /* mmap */
        unbind(a);
        fput_mock(&file);fput_mock(&control);fput_mock(&file);
        assert(c->shutdown && file.refs==1 && dev->n==1 && r.dma_area);
        struct audio_dev *b=make();
        struct snd_pcm_runtime rb={0};struct snd_pcm_substream sb={&b->uac2,0,&rb};
        assert(!uac2_pcm_open(&sb)&&uac2_pcm_hw_params(&sb,NULL)==1&&!uac2_pcm_trigger(&sb,1));
        assert(uac2_pcm_trigger(&s,2)==-ENODEV);
        fput_mock(&file); /* munmap after a fresh bind */
        assert(!r.dma_area);
        assert(b->uac2.p_prm.ss==&sb && b->uac2.p_prm.dma_area==rb.dma_area);
        assert(!uac2_pcm_hw_free(&sb));unbind(b);return;
    }
    if(mode==4){
        assert(!uac2_pcm_trigger(&s,3));entered=0;gate=1;
        pthread_t t=launch(params,&s);while(!entered)sched_yield();
        assert(!p->dma_area&&!p->ss && uac2_pcm_trigger(&s,1)==-EBADFD);
        assert(pthread_mutex_trylock(&a->dma_lock)==EBUSY);
        pthread_t f=launch(release_pages,&s);
        unbind(a);gate=0;join(t);join(f);
    }else if(mode==5){
        p->drain=1;p->ep_enabled=true;entered=0;gate=2;
        pthread_t t=launch(callback,p);while(!entered)sched_yield();
        pthread_t u=launch(unbind,a);while(READ_ONCE(p->ep_enabled))sched_yield();
        assert(!c->shutdown && READ_ONCE(a->detached));gate=0;join(t);join(u);
    }else if(mode==7){
        p->drain=1;p->ep_enabled=true;entered=0;gate=2;
        pthread_t t=launch(callback,p);while(!entered)sched_yield();
        int old=allocs,w=rcu_wait;
        pthread_t f=launch(replace_dma,&s);while(rcu_wait==w)sched_yield();
        assert(!p->dma_area&&!p->ss && allocs==old);gate=0;join(t);join(f);
        assert(allocs==old+1 && p->dma_area && !p->ss);
        unbind(a);
    }else{
        assert(!uac2_pcm_trigger(&s,3));
        pthread_t t=launch(start,&s);unbind(a);join(t);
    }
    assert(c->shutdown&&!p->ss&&!p->dma_area&&!p->period_size&&!p->dma_bytes);
    assert(uac2_pcm_open(&s)==-ENODEV && uac2_prepare(&s)==-ENODEV);
    assert(uac2_pcm_trigger(&s,1)==-ENODEV&&uac2_pcm_trigger(&s,2)==-ENODEV);
    assert(uac2_pcm_hw_params(&s,NULL)==-ENODEV);
    assert(!uac2_pcm_trigger(&s,3)&&!uac2_pcm_hw_free(&s));put_device(dev);
}
int main(void){
    struct snd_card ctrl={0};struct snd_pcm pcm={.card=&ctrl};
    for(int i=0;i<4;i++){
        strcpy(ctrl.driver,i&1?"UAC2_Gadget":"other");strcpy(pcm.id,i&2?"UAC2 PCM":"other");
        register_timer(&pcm);assert(timers==(i==3?3:i+1));
    }
    for(int i=0;i<200;i++){
        for(fail=1;fail<=7;fail++){
            struct audio_dev *a=make();drop(a);
            if(fail==7){assert(partial->shutdown);put_device(&partial->card_dev);}
            balanced();
        }
        fail=0;
        for(int mode=0;mode<8;mode++){exercise(mode);balanced();}
    }
    assert(periods==400);
    printf("PCM PASS 200 x 15 cases; 4 timer combinations; %d callbacks; released %d audio, %d devices, %d cards\n",
           periods,freed,released,destroyed);
}
"""

with tempfile.TemporaryDirectory() as d:
    exe = Path(d)/'pcm'
    arm = sys.argv[1:] == ['--arm64']
    cross = '/crossdev/usr/aarch64-linux-gnu'
    flags = ['aarch64-linux-gnu-gcc','-static','-isystem',cross+'/include','-B'+cross+'/lib/'] if arm else [
        'gcc','-fsanitize=address,undefined','-fno-sanitize-recover=all','-no-pie']
    sp.run(flags+['-std=gnu11','-O1','-Werror','-pthread','-x','c','-','-o',exe],
           input=pre+parts+checks, text=True, check=True)
    sp.run((['/crossdev/usr/bin/qemu-aarch64'] if arm else [])+[exe],check=True,timeout=90)
