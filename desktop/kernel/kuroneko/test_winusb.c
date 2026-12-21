/* SPDX-License-Identifier: GPL-2.0 */
/* Fake configfs graph for non-unique, private-only pid.codes IDs. No USB I/O. */
#include <assert.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <stdbool.h>
typedef uint8_t u8;
typedef uint16_t u16;
#define cpu_to_le16(x) (x)
#define BUILD_BUG_ON(x) _Static_assert(!(x), #x)
struct instance {struct {struct {const char *ci_name;} cg_item;} group;};
struct usb_function {struct instance *fi;};
struct usb_configuration {int next_interface_id; struct usb_function *interface[5];};
struct usb_composite_dev {
    struct {int idVendor,idProduct,bDeviceClass,bDeviceSubClass,bDeviceProtocol;} desc;
    int use_os_string;
    struct {int n;struct usb_configuration *c;} configs;
};
#define list_is_singular(x) ((x)->n==1)
#define list_first_entry(x,t,f) ((x)->c)
#include "linda_winusb.h"

static void compare_wide(const unsigned char *p,const char *s){
    do { assert(p[0]==*s && !p[1]); p+=2; } while(*s++);
}
int main(void){
    struct instance names[3]={{{{"uvc.linda"}}},{{{"uac2.linda"}}},{{{"ffs.adb"}}}};
    struct usb_function v={names}, a={names+1}, d={names+2};
    struct usb_configuration c={5,{&v,&v,&a,&a,&d}};
    struct usb_composite_dev dev={{0x1209,2,239,2,1},0,{1,&c}};
    u8 b[147];
    const unsigned req[][5]={{128,6,0x3ee,0,18},{192,73,0,4,40},{193,73,4,5,146}};
    for(unsigned i=0;i<3;i++){
        const unsigned *r=req[i];
        for(unsigned n=0;n<65536;n++){
            memset(b,0xaa,sizeof(b));
            int len=linda_winusb(&dev,r[0],r[1],r[2],r[3],n,b);
            assert(len==(int)(n<r[4]?n:r[4]) && b[len]==0xaa);
        }
        if(!i){assert(b[0]==18 && b[1]==3 && b[16]==73 && !b[17]);assert(!memcmp(b+2,"M\0S\0F\0T\0""1\0""0\0""0\0",14));}
        if(i==1){assert(b[0]==40 && b[8]==1 && b[16]==4 && b[17]==1 && !memcmp(b+18,"WINUSB\0",8));}
        if(i==2){
            assert(b[0]==146 && b[8]==1 && b[10]==136 && b[14]==7 && b[18]==42 && b[62]==80);
            compare_wide(b+20,"DeviceInterfaceGUIDs");
            compare_wide(b+66,"{F72FE0D4-CBCB-407D-8814-9ED673D0DD6B}");
            assert(!b[144] && !b[145]);
        }
    }
    for(unsigned i=0;i<=65535;i++) assert((linda_winusb(&dev,193,73,i,5,10,b)==10)==(i==4));
    assert(linda_winusb(&dev,0xa1,0x81,256,1,26,b)<0);
    assert(linda_winusb(&dev,0xa1,1,256,2,4,b)<0);
#define REJECT() assert(linda_winusb(&dev,128,6,0x3ee,0,18,b)<0)
    dev.desc.idProduct=1; REJECT();
    dev.desc.idProduct=2; dev.desc.idVendor=0x2717; REJECT();
    dev.desc.idVendor=0x1209; dev.configs.n=2; REJECT();
    dev.configs.n=1; dev.use_os_string=1; REJECT();
    dev.use_os_string=0; c.next_interface_id=4; REJECT();
    c.next_interface_id=5; c.interface[2]=&d; REJECT();
    c.interface[2]=&a; d.fi=NULL; REJECT();
    d.fi=names+2; names[2].group.cg_item.ci_name="ffs.mtp"; REJECT();
    puts("MS OS 1.0: 196608 lengths, 65536 interface values, MI_04 only, foreign profiles and media class requests excluded");
}
