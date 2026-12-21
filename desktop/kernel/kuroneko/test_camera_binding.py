"""Run in the patched angelican kernel tree. Check configured drivers and sysfs reporting."""
from pathlib import Path
import re
import subprocess as sp
import tempfile
import sys
import struct
import gzip

root = Path("drivers/misc/mediatek/imgsensor")
common = root / "src/common/v1"
src = (common / "imgsensor.c").read_text()
hdr = (root / "inc/kd_imgsensor.h").read_text()
table = (common / "imgsensor_sensor_list.c").read_text()
config = Path("../out/.config").read_text()
names = re.search(r'^CONFIG_CUSTOM_KERNEL_IMGSENSOR="(.*)"$', config, re.M)[1].split()
assert names == ["hynix_hi1337_iiii", "gc_gc5035_ii", "ov_ov02b_v"]
legacy = sys.argv[1:] == ["--old"]
rows = []
for name, key, expected in zip(names, ["HYNIX_HI1337_IIII","GC_GC5035_II","OV02B_V"], [0x133a,0x5036,0x2f]):
    numeric = int(re.search(r'#define\s+'+key+r'_SENSOR_ID\s+(\w+)', hdr)[1], 0)
    assert numeric == expected
    macro = "SENSOR_DRVNAME_"+name.upper()
    actual = re.search(r'#define\s+'+macro+r'\s+"(\w+)"',hdr)[1]
    assert actual == ("ov_ov02b_iii" if legacy and expected==47 else name)
    assert re.search(r'#if defined\('+name.upper()+r'\)\s+\{\s*'+key+r'_SENSOR_ID,\s*'+macro+r',\s*'+name.upper()+r'_SensorInit\}',table)
    rows.append(actual)
    if len(sys.argv)==2 and not legacy:
        image = gzip.decompress(Path(sys.argv[1]).read_bytes())
        assert image.count(struct.pack('<I',numeric)+name.encode()+b'\0') == 1
        assert (' '+name.upper()+'_SensorInit\n') in Path('../out/System.map').read_text()
start=src.index('driver_name = strsep(&psensor_list_config')
search=src[start:src.index('get_search_list = false;',start)]
start=src.index('static ssize_t imgsensor_name_show(')
show=src[start:src.index('\n}',start)+2]
slot = ""
if not legacy:
    start=src.index("static int angelican_hal_slot(")
    assert re.search(r"ret = angelican_hal_slot\(\s*psensor_inst->psensor_name\);",src)
    slot=src[start:src.index("\n}",start)+2]
c=r"""
#include <sys/types.h>
#include <stdio.h>
#include <string.h>
#include <assert.h>
#include <errno.h>
""" + slot + r"""
#define MAX_NUM_OF_SUPPORT_SENSOR 4
#define no_printk(...) ((void)0)
struct device; struct device_attribute;
static char imgsensor_name[128];
struct entry {char *name; void *init;} pSensorList[4]={""" + ','.join('{"'+n+'",(void *)1}' for n in rows) + '};\n' + show + r"""
int main(void){
#if COUNT == 3
    assert(angelican_hal_slot("hynix_hi1337_iiii")==3);
    assert(angelican_hal_slot("gc_gc5035_ii")==5);
    assert(angelican_hal_slot("ov_ov02b_v")==20);
    assert(angelican_hal_slot("ov_ov02b_iii")==-EIO);
#endif
    int i=0,j,orderedSearchList[4]={-1,-1,-1,-1};
    char config[]=""" + '"'+' '.join(names)+'";' + r"""
    char *psensor_list_config=config,*driver_name;
""" + search + r"""
    for(j=0;j<i;j++){
        assert(orderedSearchList[j]==j);
        strcat(imgsensor_name,pSensorList[orderedSearchList[j]].name);
        strcat(imgsensor_name,";");
    }
    char info[256]={0};
    imgsensor_name_show(NULL,NULL,info);
    printf("%d drivers in search list\n%s",i,info);
    assert(i==COUNT && strstr(info,"WIDE=hynix_hi1337_iiii\n") && strstr(info,"FRONT=gc_gc5035_ii\n"));
    assert((strstr(info,"DEPTH=ov_ov02b_v\n")!=NULL)==(COUNT==3));
}
"""
with tempfile.TemporaryDirectory() as d:
    exe=Path(d)/'check'
    sp.run(['gcc','-O1','-no-pie','-fsanitize=address,undefined','-fno-sanitize-recover=all',
            '-DCOUNT='+('2' if legacy else '3'),'-x','c','-','-o',exe],input=c,text=True,check=True)
    sp.run([exe],check=True,timeout=10)
