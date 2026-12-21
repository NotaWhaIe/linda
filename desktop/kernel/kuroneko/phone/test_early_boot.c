// Run from the isolated Linux package scratch tree, with its generated bundle.h.
// Exercise early.c including the non-TEST branch. No kernel mount/insmod calls.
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
#include <stdlib.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <linux/magic.h>
static int active,rollback,removed,checks,attached,injected;
static int pins[256],target_reads,tree_reads;
static int fake_chmod(const char *,mode_t);
static int fake_fs(const char *,struct statfs *);
static int fake_rmdir(const char *);
static int fake_fstat(int,struct stat *);
static ssize_t fake_write(int,const void *,size_t);

#ifdef NDEBUG
#error assertions required
#endif
static int fault, binds, detached, step;
static const char *machine;
static int fake_uname(struct utsname *);
static int fake_mount(const char *,const char *,const char *,unsigned long,const char *);
static int fake_detach(const char *,int);
static int fake_stat(const char *,struct stat *);
static int fake_lstat(const char *,struct stat *);
static int fake_open(const char *,int,...);
static ssize_t fake_label(const char *,const char *,void *,size_t);
static const char *local(const char *);
#define main run_early
#define geteuid() (fault==1 ? 1000 : 0)
#define uname fake_uname
#define mount fake_mount
#define umount2 fake_detach
#define lgetxattr fake_label
#define stat(p,s) fake_stat(p,s)
#define lstat fake_lstat
#define fstat fake_fstat
#define statfs(p,s) fake_fs(p,s)
#define write fake_write
#define open fake_open
#define mkdir(p,m) (fault==10 ? -1 : mkdir(local(p),m))
#define chmod(p,m) fake_chmod(p,m)
#define rmdir fake_rmdir
#define opendir(p) opendir(local(p))
#define LINDA_EARLY_SIMULATION
#include "early.c"
#undef main
#undef open
#undef mkdir
#undef chmod
#undef stat
#undef opendir
#undef lstat
#undef fstat
#undef rmdir
#undef write
#undef statfs

static const char *local(const char *p){
    if(!strcmp(p,TARGET)) return fault==7 ? "absent" : "/inspect49/modules";
    assert(!strncmp(p,STAGE,strlen(STAGE)) && !strstr(p,".."));
    return p+5; // /dev/linda-modules -> linda-modules in scratch dir
}
static int fake_uname(struct utsname *u){
    if(fault==22) return -1;
    strcpy(u->machine,fault==21?"armv7l":machine);
    strcpy(u->release,fault==2?"4.9.190-perf-ga6496c1":EXPECTED_RELEASE);
    strcpy(u->version,fault==3?"other":EXPECTED_VERSION);
    return 0;
}
static int fake_open(const char *p,int flags,...){
    if(flags&O_PATH) {
        int is_target=!strcmp(p,TARGET);
        assert(is_target || !strcmp(p,STAGE));
        int fd=open(local(is_target && !active?TARGET:STAGE),flags);
        if(fd<0) return fd;
        assert(fd<256);
        pins[fd]=is_target?(active?4:1):(attached?3:2);
        if(is_target && active && ++target_reads>1 && fault==41) pins[fd]=5;
        if(!is_target && attached && ++tree_reads>3 && fault==42) pins[fd]=6;
        return fd;
    }
    if(!strncmp(p,"/proc/self/fdinfo/",18)){
        int fd=atoi(p+18);
        assert(fd>0 && fd<256);
        if(fault==43 && pins[fd]==1) return -1;
        if(fault==44 && pins[fd]==4) return -1;
        int info=open("fdinfo",O_CREAT|O_RDWR|O_TRUNC,0600);
        assert(info>=0);
        if(fault==45) assert(dprintf(info,"pos:\t0\nmnt_id:\t2x\n")>0);
        else if(fault==46) assert(dprintf(info,"pos:\t0\nmnt_id:\t1\nmnt_id:\t2\n")>0);
        else assert(dprintf(info,"pos:\t0\nflags:\t01234\nmnt_id:\t%d\n",pins[fd])>0);
        assert(!lseek(info,0,SEEK_SET));
        return info;
    }
    if(!strcmp(p,"/proc/self/attr/current")) return open("context",flags);
    if(!strcmp(p,"/sys/fs/selinux/enforce")){
        checks++;
        if(fault==37 && checks>1) return -1;
        return open("enforce",flags);
    }
    assert((flags & (O_EXCL|O_NOFOLLOW))==(O_EXCL|O_NOFOLLOW));
    assert(!strncmp(p,STAGE "/",strlen(STAGE)+1));
    if(fault==14 && strstr(p,"gps_drv")) return -1;
    return open(local(p),flags,0600);
}
static int fake_stat(const char *p,struct stat *s){
    assert(!strcmp(p,"/proc/1/ns/mnt") || !strcmp(p,"/proc/self/ns/mnt"));
    s->st_dev=1;
    s->st_ino=1+(fault==6 && strstr(p,"self"));
    return fault==18 ? -1 : 0;
}
static int fake_lstat(const char *p,struct stat *s){
    if(!strcmp(p,TARGET) || !strcmp(p,INIT_TARGET) || !strcmp(p,STAGE)){
        int tmp=!strcmp(p,STAGE) || active;
        int rc=lstat(tmp?local(STAGE):local(TARGET),s);
        if(!rc && fault==23 && !tmp) s->st_gid=0;
        if(!rc && fault==24 && tmp) s->st_mode|=0020;
        if(!rc && fault==25 && active && !strcmp(p,INIT_TARGET)) s->st_ino++;
        if(!rc && fault==39 && active && !strcmp(p,TARGET)) s->st_ino++;
        if(!rc && fault==26 && !tmp && !strcmp(p,INIT_TARGET)) s->st_ino++;
        return rc;
    }
    assert(!strncmp(p,"/sys/module/",12));
    if((fault==8 || (fault==27 && step)) && strstr(p,"wmt_drv")) return 0;
    errno=fault==9?EACCES:ENOENT;
    return -1;
}
static int fake_fstat(int fd,struct stat *s){
    int rc=fstat(fd,s);
    if(!rc && step && S_ISREG(s->st_mode)){
        if(fault==28) s->st_uid=1000;
        if(fault==29) s->st_gid=2000;
        if(fault==30) s->st_mode|=0100;
        if(fault==31) s->st_nlink++;
    }
    return rc;
}
static ssize_t fake_write(int fd,const void *p,size_t n){
    if(fault==32) {errno=ENOSPC;return -1;}
    if(fault==47 && !injected++) return write(fd,p,n/2);
    if(fault==48 && !injected++) {errno=EINTR;return -1;}
    if(fault==49) return 0;
    return write(fd,p,n);
}
static int fake_chmod(const char *p,mode_t mode){
    if(fault==50) return -1;
    return chmod(local(p),mode);
}
static int fake_fs(const char *p,struct statfs *s){
    assert(!strcmp(p,active?TARGET:STAGE));
    s->f_type=fault==33?0:TMPFS_MAGIC;
    s->f_flags=ST_RDONLY|ST_NOSUID|ST_NODEV|ST_NOEXEC;
    if(fault==34) s->f_flags&=~ST_RDONLY;
    return (fault==35 || fault==40) && active?-1:0;
}
static int fake_rmdir(const char *p){
    assert(!strcmp(p,STAGE));
    removed++;
    if(fault==36) return -1;
    // The backing files in this mock live on disk, never on a real mount.
    if(!active) return rmdir(local(p));
    return 0;
}
static ssize_t fake_label(const char *p,const char *name,void *buf,size_t sz){
    const char expected[]="u:object_r:vendor_file:s0";
    assert(!strcmp(name,"security.selinux") && sz>=sizeof(expected));
    if((fault==12 && !strcmp(p,TARGET)) || (fault==13 && !strcmp(p,STAGE)) ||
       (fault==15 && !strcmp(p,TARGET "/wmt_drv.ko")) ||
       (fault==19 && !strcmp(p,STAGE "/wmt_drv.ko"))) return -1;
    if(fault==20 && !strcmp(p,STAGE "/met.ko")){
        int fd=open(local(p),O_WRONLY);
        assert(fd>=0 && write(fd,"X",1)==1 && !close(fd));
    }
    memcpy(buf,expected,sizeof(expected));
    return sizeof(expected);
}
static int fake_mount(const char *src,const char *dst,const char *fs,unsigned long flags,const char *opt){
    const unsigned long safe=MS_NOSUID|MS_NODEV|MS_NOEXEC;
    if(!step++){
        assert(!strcmp(src,"tmpfs") && !strcmp(dst,STAGE) && !strcmp(fs,"tmpfs"));
        assert(flags==safe);
        // Same condition as the MIUI policy probe. Missing fscontext
        // makes the file type the filesystem type and denies associate.
        assert(!strcmp(opt,"mode=0700,uid=0,gid=2000,size=16m,fscontext=u:object_r:tmpfs:s0,context=u:object_r:vendor_file:s0"));
        if(fault==11) return -1;
        attached=1;
        return chown(local(STAGE),0,2000);
    }
    if(step==2){
        assert(!src && !strcmp(dst,STAGE) && !fs && !opt);
        assert(flags==(safe|MS_RDONLY|MS_REMOUNT));
        return fault==16?-1:0;
    }
    assert(step==3 && !strcmp(src,STAGE) && !strcmp(dst,TARGET) && flags==MS_BIND && !fs && !opt);
    assert(checks==2 && !active);
    if(fault==17) return -1;
    ++binds; active=1;
    return 0;
}
static int fake_detach(const char *p,int flag){
    assert(flag==(MNT_DETACH|UMOUNT_NOFOLLOW));
    if(!strcmp(p,TARGET)){
        assert(active && fault!=39 && fault!=41 && fault!=44);
        if(fault==40) return -1;
        rollback++;
        active=0;
        return 0;
    }
    assert(!strcmp(p,STAGE));
    assert(fault!=42);
    ++detached;
    if(fault==38) return -1;
    attached=0;
    if(!active){
        for(unsigned i=0;i<COUNT;i++){
            char name[128];snprintf(name,sizeof(name),"%s/%s",local(STAGE),mods[i].name);
            assert(!unlink(name) || errno==ENOENT);
        }
    }
    return 0;
}
static void make_file(const char *name,const char *content){
    FILE *f=fopen(name,"wx");
    assert(f && fputs(content,f)>=0 && !fclose(f));
}
static void exercise(const char *reported){
    machine=reported;
    const int codes[]={0,1,1,1,8,8,7,2,3,3,4,5,2,12,13,2,17,21,7,15,19,1,1,
                       2,18,7,2,3,19,19,19,19,14,18,18,7,9,8,9,10,
                       10,10,9,11,10,11,11,0,0,14,15};
    for(fault=0;fault<(int)(sizeof(codes)/sizeof(*codes));fault++){
        char path[]="/tmp/linda-early.XXXXXX";
        assert(mkdtemp(path) && !chdir(path));
        make_file("context",fault==4?"u:r:init:s0":"u:r:magisk:s0");
        make_file("enforce",fault==5?"0":"1");
        binds=detached=step=active=rollback=removed=checks=0;
        attached=injected=target_reads=tree_reads=0;
        int code=run_early();
        if(code!=codes[fault]) fprintf(stderr,"case %d: rc=%d expected %d\n",fault,code,codes[fault]);
        int success=fault==0 || fault==47 || fault==48;
        int unknown=fault==39 || fault==40 || fault==41 || fault==44;
        assert(code==codes[fault] && active==(success || unknown) && detached==(step && fault!=11 && fault!=42));
        assert(rollback==(fault==25 || fault==35 || fault==36 || fault==38 || fault==42));
        assert(binds==active+rollback && removed==(step && fault!=38 && fault!=42));
        if(!binds && step) assert(access(local(STAGE),F_OK)==-1 && errno==ENOENT);
        if(code==1) assert(step==0);
        printf("case %d: rc=%d, binds=%d, detach=%d, rollback=%d, active=%d\n",fault,code,binds,detached,rollback,active);
        if(binds){
            for(unsigned i=0;i<COUNT;i++){
                char name[128];snprintf(name,sizeof(name),"%s/%s",local(STAGE),mods[i].name);
                assert(!unlink(name));
            }
            assert(!rmdir(local(STAGE)));
        }
        assert(!unlink("fdinfo") || errno==ENOENT);
        assert(!unlink("context") && !unlink("enforce") && !chdir("/") && !rmdir(path));
    }
    printf("early.c %s: 3 successes including short write and EINTR, 48 faults refused, no live mounts\n",machine);
}
int main(void){
    setbuf(stdout,NULL);
    exercise("aarch64");
    exercise("armv8l");
}
