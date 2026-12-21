"""Compile the real FS/HS descriptor and request calculations from the patched tree."""
from pathlib import Path
import re
import subprocess
import tempfile


def packet_test(source):
    def section(start, stop):
        pos = source.index(start)
        return source[pos:source.index(stop, pos)]

    for expr in (
        r'#define USB_XFERS\s+2\b',
        r'prm->max_psize = hs_epin_desc.wMaxPacketSize;',
        r'prm->rbuf = kzalloc\(prm->max_psize \* USB_XFERS, GFP_KERNEL\);',
        r'req->buf = prm->rbuf \+ i \* prm->max_psize;',
        r'prm->ureq\[i\].req->length = req_len;',
    ):
        assert re.search(expr, source), expr
    desc = section('static struct usb_endpoint_descriptor fs_epin_desc', '/* CS AS ISO IN Endpoint')
    sizing = section('static void set_ep_max_packet_size', 'static int\nafunc_bind')
    bind = section('set_ep_max_packet_size(uac2_opts, &fs_', 'agdev->in_ep = usb_ep_autoconfig')
    stream = section('if (gadget->speed == USB_SPEED_FULL)', 'uac2->p_residue = 0;')
    channels = section('uint num_channels(uint chanmask)', 'static void\nagdev_iso_complete')
    return r'''
#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
typedef unsigned uint;
typedef uint16_t u16;
#define USB_DT_ENDPOINT_SIZE 7
#define USB_DT_ENDPOINT 5
#define USB_DIR_IN 128
#define USB_ENDPOINT_XFER_ISOC 1
#define USB_ENDPOINT_SYNC_ASYNC 4
#define USB_SPEED_FULL 2
#define cpu_to_le16(x) (x)
#define le16_to_cpu(x) (x)
#define DIV_ROUND_UP(n,d) (((n)+(d)-1)/(d))
#define min_t(t,a,b) ((t)(a)<(t)(b)?(t)(a):(t)(b))
struct usb_endpoint_descriptor {
    uint8_t bLength, bDescriptorType, bEndpointAddress, bmAttributes;
    u16 wMaxPacketSize;
    uint8_t bInterval;
};
struct f_uac2_opts { int p_chmask,p_srate,p_ssize,c_chmask,c_srate,c_ssize; };
''' + desc + channels + sizing + r'''
int main(void) {
    struct f_uac2_opts config = {1,48000,2,0,0,0}, *uac2_opts=&config, *opts=&config;
    struct { unsigned speed; } bus, *gadget=&bus;
    struct { unsigned p_framesize, p_interval, p_pktsize, p_pktsize_residue; } chip, *uac2=&chip;
    struct { unsigned max_psize; } buffers, *prm=&buffers;
    struct usb_endpoint_descriptor *ep_desc;
    unsigned factor, rate;
    int req_len;
    for (bus.speed=2; bus.speed<=3; ++bus.speed) {
''' + bind + r'''
        prm->max_psize = hs_epin_desc.wMaxPacketSize;
''' + stream + r'''
        assert(ep_desc == (bus.speed==2 ? &fs_epin_desc : &hs_epin_desc));
        assert(ep_desc->bmAttributes == 5 && uac2->p_interval == 1000);
        assert(ep_desc->wMaxPacketSize == 98 && prm->max_psize == 98);
        assert(req_len == 96 && uac2->p_pktsize_residue == 0);
        assert(req_len * uac2->p_interval == 48000 * 2);
    }
}
'''


if __name__ == '__main__':
    audio = Path('drivers/usb/gadget/function/f_uac2.c').read_text()
    with tempfile.TemporaryDirectory() as tmp:
        exe = Path(tmp) / 'packet'
        subprocess.run(['gcc', '-Wall', '-Wextra', '-Werror', '-O2', '-x', 'c', '-', '-o', exe],
                       input=packet_test(audio), text=True, check=True)
        subprocess.run([exe], check=True)
    print('UAC2 FS/HS: 98 bytes advertised, 96 bytes per ms requested, zero residue')
