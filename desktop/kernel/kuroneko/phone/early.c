// Boot-only, atomic substitution. Keep MIUI's insmod triggers and order.
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <sys/utsname.h>
#include <sys/xattr.h>
#include <assert.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <linux/magic.h>
#include "bundle.h"
#include "module_hash.h"

// Only the unit test and the mock mount harness also run on the build host.
#if !defined(TEST) && !defined(LINDA_EARLY_SIMULATION)
#if !defined(__aarch64__) || !defined(__AARCH64EL__) || !defined(__LP64__)
#error "linda-early requires a little-endian AArch64 LP64 executable"
#endif
#endif

#define TARGET "/vendor/lib/modules"
#define STAGE "/dev/linda-modules"
#define COUNT (sizeof(mods)/sizeof(mods[0]))
static int matches(const char *machine,const char *release,const char *version){
    // MIUI's 32-bit init can pass PER_LINUX32 through exec of our static
    // AArch64 ELF. uname then reports armv8l even in the native executable.
    return (!strcmp(machine,"aarch64") || !strcmp(machine,"armv8l")) &&
        !strcmp(release,EXPECTED_RELEASE) && !strcmp(version,EXPECTED_VERSION);
}
_Static_assert(COUNT==8,"unexpected module count");
static int identical(int dir,unsigned i,int stock){
    int fd=openat(dir,mods[i].name,O_RDONLY|O_NOFOLLOW|O_NONBLOCK|O_CLOEXEC);
    if(fd<0) return 0;
    struct stat s;
    int ok=!fstat(fd,&s) && S_ISREG(s.st_mode) && (s.st_mode&07777)==0644 &&
        !s.st_uid && !s.st_gid && s.st_nlink==1 &&
        s.st_size==(stock?mods[i].size:mods[i].end-mods[i].start) &&
        module_digest(fd,i,stock);
    return !close(fd) && ok;
}
static int check(const char *dir,int original) {
    DIR *d=opendir(dir);
    if(!d) return -1;
    unsigned seen=0;
    struct dirent *e;
    while((errno=0,(e=readdir(d)))) {
        if(!strcmp(e->d_name,".") || !strcmp(e->d_name,"..")) continue;
        unsigned i=0;
        while(i<COUNT && strcmp(e->d_name,mods[i].name)) i++;
        if(i==COUNT || (seen&(1U<<i)) || !identical(dirfd(d),i,original)) break;
        seen|=1U<<i;
    }
    int ok=!e && !errno && seen==(1U<<COUNT)-1;
    closedir(d);
    return ok?0:-1;
}
static int domain_ok(const char *data, ssize_t n) {
    const char expected[]="u:r:magisk:s0";
    return (n==(ssize_t)sizeof(expected)-1 ||
            (n==(ssize_t)sizeof(expected) && !data[n-1])) &&
           !memcmp(data,expected,sizeof(expected)-1);
}
#ifndef TEST
static int expected_context(void) {
    char buf[64];
    int fd=open("/proc/self/attr/current",O_RDONLY|O_CLOEXEC);
    if(fd<0) return 0;
    ssize_t n=read(fd,buf,sizeof(buf));
    close(fd);
    if(!domain_ok(buf,n)) return 0;
    fd=open("/sys/fs/selinux/enforce",O_RDONLY|O_CLOEXEC);
    if(fd<0) return 0;
    n=read(fd,buf,sizeof(buf));
    close(fd);
    return n==1 && buf[0]=='1';
}
static int wrong_label(const char *path) {
    char ctx[256];
    const char wanted[]="u:object_r:vendor_file:s0";
    ssize_t n=lgetxattr(path,"security.selinux",ctx,sizeof(ctx));
    return n!=(ssize_t)sizeof(wanted) || memcmp(ctx,wanted,sizeof(wanted));
}
static int same_dir(const char *path,const struct stat *wanted) {
    struct stat st;
    return !lstat(path,&st) && S_ISDIR(st.st_mode) && !st.st_uid && st.st_gid==2000 &&
        (st.st_mode&07777)==0755 && st.st_dev==wanted->st_dev && st.st_ino==wanted->st_ino;
}
static int sealed(const char *path) {
    struct statfs fs;
    const unsigned long required=ST_RDONLY|ST_NOSUID|ST_NODEV|ST_NOEXEC;
    return !statfs(path,&fs) && fs.f_type==TMPFS_MAGIC && (fs.f_flags&required)==required;
}
static int unloaded(void) {
    for(unsigned i=0;i<COUNT;i++) {
        char path[128];snprintf(path,sizeof(path),"/sys/module/%s",mods[i].id);
        struct stat st;
        if(!lstat(path,&st) || errno!=ENOENT) return 0;
    }
    return 1;
}
struct anchor {
    int fd;
    unsigned id;
    struct stat st;
};

// Keep a reference until cleanup, so the kernel cannot reuse this mount ID.
static unsigned mount_id(int fd) {
    char path[64], buf[512];
    snprintf(path,sizeof(path),"/proc/self/fdinfo/%d",fd);
    int info=open(path,O_RDONLY|O_CLOEXEC);
    if(info<0) return 0;
    size_t off=0;
    while(off<sizeof(buf)-1) {
        ssize_t n=read(info,buf+off,sizeof(buf)-1-off);
        if(n<0 && errno==EINTR) continue;
        if(n<0) {off=0; break;}
        if(!n) break;
        off+=(size_t)n;
    }
    if(close(info) || off==sizeof(buf)-1) return 0;
    buf[off]='\0';
    char *p=strstr(buf,"\nmnt_id:\t");
    if(!p || strstr(p+1,"\nmnt_id:\t")) return 0;
    p+=9;
    unsigned id=0;
    while(*p>='0' && *p<='9') {
        unsigned digit=(unsigned)(*p++-'0');
        if(id>(2147483647U-digit)/10) return 0;
        id=id*10+digit;
    }
    return *p=='\n'?id:0;
}
static int capture(const char *path,struct anchor *pin) {
    pin->fd=open(path,O_PATH|O_CLOEXEC|O_NOFOLLOW|O_DIRECTORY);
    if(pin->fd<0 || fstat(pin->fd,&pin->st) || !S_ISDIR(pin->st.st_mode)) return 0;
    pin->id=mount_id(pin->fd);
    return pin->id!=0;
}
static int equals(const struct stat *a,const struct stat *b) {
    return a->st_dev==b->st_dev && a->st_ino==b->st_ino;
}
static int unchanged(const char *path,const struct anchor *pin) {
    struct anchor now={.fd=-1};
    int ok=capture(path,&now) && now.id==pin->id && equals(&pin->st,&now.st);
    if(now.fd>=0) close(now.fd);
    return ok;
}
static int write_all(int fd,const unsigned char *src,size_t left) {
    while(left) {
        ssize_t n=write(fd,src,left);
        if(n<0 && errno==EINTR) continue;
        if(n<=0) return 0;
        src+=n;
        left-=(size_t)n;
    }
    return 1;
}
static int prepare(const struct anchor *stage) {
    if(wrong_label(STAGE)) return 12;
    for(unsigned i=0;i<COUNT;i++){
        char dest[128];
        snprintf(dest,sizeof(dest),STAGE "/%s",mods[i].name);
        int fd=open(dest,O_WRONLY|O_EXCL|O_CREAT|O_NOFOLLOW|O_CLOEXEC,0600);
        if(fd<0) return 13;
        int ok=write_all(fd,mods[i].start,mods[i].end-mods[i].start);
        if(close(fd) || !ok) return 14;
        if(chmod(dest,0644) || wrong_label(dest)) return 15;
    }
    if(!unchanged(STAGE,stage)) return 16;
    if(chmod(STAGE,0755)) return 15;
    if(mount(NULL,STAGE,NULL,MS_REMOUNT|MS_RDONLY|MS_NOSUID|MS_NODEV|MS_NOEXEC,NULL)) return 17;
    if(!sealed(STAGE) || !same_dir(STAGE,&stage->st) || wrong_label(STAGE)) return 18;
    return check(STAGE,0)?19:0;
}
#define INIT_TARGET "/proc/1/root" TARGET
static int visible(const struct stat *tree) {
    return same_dir(TARGET,tree) && same_dir(INIT_TARGET,tree);
}
int main(void) {
    struct utsname u;
    if(geteuid() || uname(&u) || !matches(u.machine,u.release,u.version)) return 1;
    if(!expected_context()) return 8;
    struct stat init_ns,here,original;
    if(stat("/proc/1/ns/mnt",&init_ns) || stat("/proc/self/ns/mnt",&here) ||
       init_ns.st_dev!=here.st_dev || init_ns.st_ino!=here.st_ino) return 7;
    if(lstat(TARGET,&original) || !visible(&original) || wrong_label(TARGET) || check(TARGET,1)) return 2;
    for(unsigned i=0;i<COUNT;i++){
        char src[128];
        snprintf(src,sizeof(src),TARGET "/%s",mods[i].name);
        if(wrong_label(src)) return 2;
    }
    if(!unloaded()) return 3;
    struct anchor vendor={.fd=-1},base={.fd=-1},tree={.fd=-1},published={.fd=-1};
    int rc=11,bound=0;
    if(!capture(TARGET,&vendor) || !equals(&vendor.st,&original)) goto done;
    if(mkdir(STAGE,0700)) {rc=4; goto done;}
    if(!capture(STAGE,&base)) {rc=9; goto done;}
    if(mount("tmpfs",STAGE,"tmpfs",MS_NOSUID|MS_NODEV|MS_NOEXEC,
             "mode=0700,uid=0,gid=2000,size=16m,fscontext=u:object_r:tmpfs:s0,context=u:object_r:vendor_file:s0")){
        rc=5;
        goto remove_dir;
    }
    // Never unmount by name when ownership cannot be established.
    if(!capture(STAGE,&tree) || tree.id==base.id || tree.st.st_uid ||
       tree.st.st_gid!=2000 || (tree.st.st_mode&07777)!=0700) {
        rc=9;
        goto done;
    }
    rc=prepare(&tree);
    if(!rc && (!visible(&original) || !unchanged(TARGET,&vendor))) rc=20;
    if(!rc && !unloaded()) rc=3;
    if(!rc && !expected_context()) rc=8;
    if(!rc && !unchanged(STAGE,&tree)) rc=16;
    if(!rc) {
        if(mount(STAGE,TARGET,NULL,MS_BIND,NULL)) rc=21;
        else {
            bound=1;
            if(!capture(TARGET,&published) || published.id==vendor.id ||
               published.id==tree.id || !equals(&tree.st,&published.st)) rc=10;
        }
    }
    if(!unchanged(STAGE,&tree) || umount2(STAGE,MNT_DETACH|UMOUNT_NOFOLLOW)) {
        if(rc!=10) rc=9;
        goto verify;
    }
remove_dir:
    if(!unchanged(STAGE,&base) || rmdir(STAGE)) {
        if(rc!=10) rc=9;
    }
verify:
    if(bound && rc!=10) {
        if(!unchanged(TARGET,&published) || !same_dir(TARGET,&tree.st)) rc=10;
        else if(rc || !visible(&tree.st) || !sealed(TARGET) || wrong_label(TARGET)){
            // A privileged concurrent change after the last check remains possible.
            if(!unchanged(TARGET,&published) || umount2(TARGET,MNT_DETACH|UMOUNT_NOFOLLOW) ||
               !visible(&original) || !unchanged(TARGET,&vendor)) rc=10;
            else if(!rc) rc=7;
        }
    }
done:
    if(published.fd>=0) close(published.fd);
    if(tree.fd>=0) close(tree.fd);
    if(base.fd>=0) close(base.fd);
    if(vendor.fd>=0) close(vendor.fd);
    return rc;
}
#else
int main(int argc,char **argv){
    assert(argc==6 && COUNT==8);
    assert(check(argv[5],1));
    assert(domain_ok("u:r:magisk:s0",13) && domain_ok("u:r:magisk:s0",14));
    assert(!domain_ok("u:r:init:s0",11) && !domain_ok("u:r:magisk:s01",14));
    assert(check(argv[4],0));
    const char *allowed[]={"aarch64","armv8l"};
    for(unsigned i=0;i<2;i++){
        assert(matches(allowed[i],EXPECTED_RELEASE,EXPECTED_VERSION));
        assert(!matches(allowed[i],"4.9.190-perf-ga6496c1",EXPECTED_VERSION));
        assert(!matches(allowed[i],EXPECTED_RELEASE,"different build"));
    }
    const char *wrong[]={"","armv7l","armv8","armv8l-extra","armv8b","x86_64","aarch64_be"};
    for(unsigned i=0;i<sizeof(wrong)/sizeof(*wrong);i++)
        assert(!matches(wrong[i],EXPECTED_RELEASE,EXPECTED_VERSION));
    assert(!check(argv[1],1) && !check(argv[2],0) && check(argv[3],0));
    puts("Boot gate: aarch64 and armv8l accepted for the exact build only. Invalid architectures and bad bundles refused.");
}
#endif
