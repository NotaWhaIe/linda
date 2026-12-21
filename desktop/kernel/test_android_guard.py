"""Run the real patched android_device_create/destroy with a fake Linux device core."""
from pathlib import Path
import subprocess
import tempfile

source = Path("drivers/usb/gadget/configfs.c").read_text()
start = source.index("static int android_device_create(")
end = source.index("#else\nstatic inline int android_device_create", start)
mock = r"""
#include <assert.h>
#include <errno.h>
#include <stdlib.h>
#include <stdbool.h>
#define MAX_USB_STRING_WITH_NULL_LEN 128
#define GFP_KERNEL 0
#define INIT_WORK(w, f) ((void)0)
#define MKDEV(x,y) 0
#define IS_ERR(x) ((x)==&failure)
#define PTR_ERR(x) (-EEXIST)
#define pr_info(...) ((void)0)
struct gadget_info {int work;};
struct device {void *data;};
struct device_attribute {int id;};
static struct device live, failure, *android_device;
static struct device_attribute one, two, *android_usb_attributes[]={&one,&two,NULL};
static struct {struct {int func;} work;} usb_state_monitor_dw;
static int scenario, calls, monitors, released, android_class;
static char *serial_string;
static struct device *device_create(int c,void*p,int n,void*d,const char*s) {
    calls++;
    return scenario==1 ? &failure : &live;
}
static void *kzalloc(int size,int flags){return scenario==2 ? NULL : calloc(1,size);}
#define kfree free
static void device_unregister(struct device*d){assert(d==&live && !monitors);released++;}
static void dev_set_drvdata(struct device*d,void*p){d->data=p;}
static void *dev_get_drvdata(struct device*d){return d->data;}
static int device_create_file(struct device*d,struct device_attribute*a) {
    return scenario==3 && a==&two ? -EIO : 0;
}
static void device_remove_file(struct device*d,struct device_attribute*a){}
static void usb_state_monitor_work(void){usb_state_monitor_dw.work.func=1;monitors++;}
static void cancel_delayed_work_sync(void*w){assert(monitors==1);monitors--;}
static void cancel_work_sync(int*w){assert(!monitors);}
"""
test = r"""
int main(void) {
    struct gadget_info g1={0}, extra={0};
    int errors[]={0,-EEXIST,-ENOMEM,-EIO};
    for (scenario=1;scenario<=3;scenario++) {
        assert(android_device_create(&g1)==errors[scenario]);
        assert(!android_device && !serial_string && !monitors);
    }
    assert(released==2);
    scenario=0;
    for(int i=0;i<1000;i++){
        assert(!android_device_create(&g1));
        int before=calls;
        scenario=1;
        assert(android_device_create(&extra)==-EBUSY);
        assert(calls==before && monitors==1 && android_device==&live);
        assert(dev_get_drvdata(android_device)==&g1);
        android_device_destroy();
        assert(!android_device && !serial_string && !monitors);
        scenario=0;
    }
    assert(released==1002);
    return 0;
}
"""
with tempfile.TemporaryDirectory() as folder:
    binary = Path(folder, "guard")
    subprocess.run(["cc", "-std=c11", "-Wall", "-Werror", "-x", "c", "-", "-o", binary],
                   input=mock + source[start:end] + test, text=True, check=True)
    subprocess.run([binary], check=True)
    print("Mock device core: 3 failures and 1000 duplicate/create/destroy cycles passed.")
