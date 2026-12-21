// Fixed modes only, no shell commands from the app. A separate session owns
// rollback before any configfs mutation. Only a fixed script beside this ELF runs.
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#ifdef TEST
#ifndef SHELL
#define SHELL "/bin/sh"
#endif
#define LOCAL_LIMIT 1400
#define START 1300
#define PROOF 600
#define GRANT 1000
#define STALE 350
#define COMMAND 800
#define CHECK 130
#else
#define SHELL "/system/bin/sh"
#define LOCAL_LIMIT 90000
#define START 15000
#define PROOF 20000
#define GRANT 13000
#define STALE 2400
#define COMMAND 6500
#define CHECK 2500
#endif
static int local_video,local_call;
static volatile sig_atomic_t quit;
static void cancel(int sig){(void)sig; quit=1;}
static long clock_ms(void){
    struct timespec t;
    clock_gettime(CLOCK_BOOTTIME,&t);
    return t.tv_sec*1000+t.tv_nsec/1000000;
}
static void pause_ms(int n){poll(NULL,0,n);}
static pid_t launch(const char *action,const char *initial,int pulse){
    pid_t parent=getpid(),pid=fork();
    if(pid!=0) return pid;
    if(setpgid(0,0) || prctl(PR_SET_PDEATHSIG,SIGKILL) || getppid()!=parent) _exit(80);
    signal(SIGTERM,SIG_DFL); signal(SIGINT,SIG_DFL); signal(SIGHUP,SIG_DFL);
    if(pulse>=0){
        if(dup2(pulse,3)<0 || fcntl(3,F_SETFD,0)) _exit(81);
    }else{
        int fd=open("/dev/null",O_RDWR);
        if(fd<0 || dup2(fd,0)<0 || dup2(fd,1)<0) _exit(82);
    }
    execl(SHELL,SHELL,"./linda-profile",action,initial,local_video?"local-video":local_call?"local-call":"normal",(char*)NULL);
    _exit(83);
}
static int finish(pid_t pid,long timeout){
    if(pid<=0) return -1;
    long deadline=clock_ms()+timeout;
    int status=0;
    for(;;){
        pid_t r=waitpid(pid,&status,WNOHANG);
        if(r==pid) return WIFEXITED(status)?WEXITSTATUS(status):-1;
        if(r<0 && errno!=EINTR) return -1;
        if(clock_ms()>=deadline) break;
        pause_ms(20);
    }
    kill(-pid,SIGKILL);kill(pid,SIGKILL);
    for(int i=0;i<100;i++){
        if(waitpid(pid,&status,WNOHANG)==pid) return -1;
        pause_ms(20);
    }
    return -2; // never unbind while a stuck kernel call may still own V4L2
}
static int command(const char *action,const char *initial){
    return finish(launch(action,initial,-1),COMMAND);
}
struct rescue {volatile int armed,adb,active;};
static struct rescue *backup;
static int ids_ok(void){
    static const char expected[]="0x1209 0x0001 0x0002\n";
    char data[sizeof(expected)];
    int fd=open("linda-ids",O_RDONLY|O_NOFOLLOW|O_NONBLOCK|O_CLOEXEC);
    if(fd<0) return 0;
    struct stat st;
    int ok=!fstat(fd,&st) && S_ISREG(st.st_mode) &&
        st.st_size==(off_t)sizeof(expected)-1 &&
        read(fd,data,sizeof(data))==(ssize_t)sizeof(expected)-1 &&
        !memcmp(data,expected,sizeof(expected)-1);
    close(fd);
    return ok;
}
static int grant(int adb){
    char c;
    struct pollfd req={0,POLLIN,0};
    const char *line=local_call?(adb?"READY call-adb\n":"READY call-none\n"):local_video?(adb?"READY video-adb\n":"READY video-none\n"):adb?"READY adb\n":"READY none\n";
    if(quit || write(1,line,strlen(line))!=(ssize_t)strlen(line) ||
       poll(&req,1,GRANT)<=0 || req.revents!=POLLIN || read(0,&c,1)!=1 || quit) return 0;
    // Older clients may send G when the laptop did not sign. Preserve ADB.
    if(local_call) return c=='C'?4:0;
    if(local_video) return c=='V'?3:0;
    return adb ? (c=='D'?2:0) : (c=='G'?1:0);
}
static int supervise(void){
    const char *initial="adb";
    if(command("probe",initial)){
        initial="none";
        if(command("probe",initial)) return 12;
    }
    backup->adb=!strcmp(initial,"adb");
    int mode=grant(backup->adb);
    if(!mode) return 13;
    int channel[2];
    if(socketpair(AF_UNIX,SOCK_STREAM|SOCK_CLOEXEC,0,channel)) return 14;
    pid_t worker=launch("start",initial,channel[1]);
    close(channel[1]);
    if(worker<=0) return 15;
    int armed=0,confirmed=0,granted=0,asked=0;
    long start=clock_ms(),last=start,check=start,proof=0;
    struct pollfd fds[]={{channel[0],POLLIN,0},{0,0,0}};
    while(!quit){
        int rc=poll(fds,2,50);
        if(fds[1].revents&(POLLHUP|POLLERR|POLLNVAL)) break;
        if(rc<0 && errno!=EINTR) break;
        long tick=clock_ms();
        if((local_video && tick-start>=LOCAL_LIMIT) || (!asked && tick-start>=START) || (asked && tick-last>=STALE) ||
           (asked && mode==2 && tick-proof>=PROOF)) break;
        if(rc>0){
            char msg;
            if(read(channel[0],&msg,1)!=1) break;
            if(msg=='B' && !granted){
                granted=1;
                if(write(channel[0],"GO\n",3)!=3) break;
            }else if(msg=='P' && granted && !armed){
                backup->armed=armed=1;
                if(quit || write(channel[0],"ARM\n",4)!=4) break;
            }
            else if(msg=='C' && armed){
                if(!asked){
                    if(command("confirm",initial) || clock_ms()-start>=START) break;
                    if(write(channel[0],mode==2?"J":"A",1)!=1) break;
                    backup->active=asked=1; confirmed=mode!=2; check=proof=clock_ms();
                }
                last=clock_ms();
            }else if(msg=='K' && asked && mode==2){
                if(command("check",initial) || clock_ms()-proof>=PROOF) break;
                if(!confirmed && write(channel[0],"A",1)!=1) break;
                confirmed=1; proof=check=clock_ms();
            }else if(msg!='W' || asked) break;
        }
        long now=clock_ms();
        if(asked && now-check>=CHECK){
            if(command("check",initial)) break;
            check=clock_ms();
        }
    }
    close(channel[0]);
    kill(-worker,SIGTERM);kill(worker,SIGTERM);
    if(finish(worker,500)==-2) return 16;
    if(!armed) return 17;
    if(backup->active && command("owner",initial)) return 29;
    // Allow the parent to finish our own transition through none after a crash.
    backup->active=0;
    for(int n=0;n<3;n++){
        int ret=command(n==0 && asked?"restore-live":"restore",initial);
        if(ret==29) return 29;
        if(ret==0) return confirmed?0:18;
        if(ret==-2) break;
        pause_ms(150);
    }
    return 19;
}
int main(int argc,char **argv){
    if(argc==2 && !strcmp(argv[1],"ids")) return ids_ok()?0:3;
    local_video=argc==2 && !strcmp(argv[1],"local-video");
    local_call=argc==2 && !strcmp(argv[1],"local-call");
    if(argc!=1 && !local_video && !local_call) return 3;
#ifndef TEST
    struct utsname u;
    if(geteuid() || uname(&u) || strcmp(u.release,"4.9.190-perf-lindalab")) return 5;
    char path[512];
    ssize_t n=readlink("/proc/self/exe",path,sizeof(path)-1);
    if(n<=0 || n>=(ssize_t)sizeof(path)-1) return 6;
    path[n]=0;
    char *slash=strrchr(path,'/');
    if(!slash) return 6;
    *slash=0;
    if(chdir(path)) return 6;
    const char *files[]={".","linda-profile","linda-uvc","linda-ids"};
    for(unsigned i=0;i<4;i++){
        struct stat st;
        if(lstat(files[i],&st) || st.st_uid!=0 || (st.st_mode&022) ||
           (i && !S_ISREG(st.st_mode))) return 7;
    }
    clearenv();setenv("PATH","/system/bin",1);
#endif
    if(!ids_ok()) return 3;
#if defined(LINDA_AUDIO) && !defined(TEST)
    // Both versions serialize against the original boot guardian's directory.
    int lock=open("/sbin",O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NOFOLLOW);
#else
    int lock=open(".",O_RDONLY|O_DIRECTORY|O_CLOEXEC);
#endif
    if(lock<0 || flock(lock,LOCK_EX|LOCK_NB)) return 11;
    backup=mmap(NULL,sizeof(*backup),PROT_READ|PROT_WRITE,MAP_SHARED|MAP_ANONYMOUS,-1,0);
    if(backup==MAP_FAILED || prctl(PR_SET_CHILD_SUBREAPER,1)<0) return 21;
    pid_t pid=fork();
    if(pid<0) return 8;
    if(pid==0){
        if(setsid()<0) _exit(9);
        signal(SIGPIPE,SIG_IGN);
        signal(SIGTERM,cancel);signal(SIGHUP,cancel);signal(SIGINT,cancel);
        _exit(supervise());
    }
    int status;
    while(waitpid(pid,&status,0)<0) if(errno!=EINTR) return 10;
    if(WIFEXITED(status)) return WEXITSTATUS(status);
    // If the detached supervisor itself died, reap the adopted worker first.
    if(backup->armed){
        // A command or grandchild may still own the profile. Reap all before retry.
        int child;
        for(int i=0;i<350;i++){
            pid_t r=waitpid(-1,&child,WNOHANG);
            if(r<0 && errno==ECHILD){
                const char *old=backup->adb?"adb":"none";
                for(int n=0;n<3;n++){
                    int rc=command(backup->active?"restore-live":"restore",old);
                    if(rc==29) return 29;
                    backup->active=0;
                    if(!rc) return 20;
                    if(rc==-2) break;
                    pause_ms(150);
                }
                return 24;
            }
            pause_ms(20);
        }
        return 25;
    }
    return 20;
}
