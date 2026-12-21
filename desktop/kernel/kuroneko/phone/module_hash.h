// SHA-256 for the static post-fs helper. No shared libraries, /data or AF_ALG.
// Call with complete 64-byte blocks; module_digest supplies final padding.
#include <stdint.h>
static uint32_t rotr32(uint32_t x,unsigned n) {
    return (x>>n)|(x<<(32-n));
}
static void hash_block(uint32_t h[8],const unsigned char *p) {
    static const uint32_t k[64]={
        0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
        0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
        0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
        0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
        0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
        0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
        0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
        0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2};
    uint32_t w[64],a=h[0],b=h[1],c=h[2],d=h[3],e=h[4],f=h[5],g=h[6],z=h[7];
    for(unsigned i=0;i<64;i++){
        if(i<16){
            w[i]=((uint32_t)p[0]<<24)|((uint32_t)p[1]<<16)|(p[2]<<8)|p[3];
            p+=4;
        }else{
            uint32_t x=w[i-15],y=w[i-2];
            w[i]=w[i-16]+(rotr32(x,7)^rotr32(x,18)^(x>>3))+w[i-7]+(rotr32(y,17)^rotr32(y,19)^(y>>10));
        }
        uint32_t t=z+(rotr32(e,6)^rotr32(e,11)^rotr32(e,25))+((e&f)^(~e&g))+k[i]+w[i];
        uint32_t u=(rotr32(a,2)^rotr32(a,13)^rotr32(a,22))+((a&b)^(a&c)^(b&c));
        z=g;g=f;f=e;e=d+t;d=c;c=b;b=a;a=t+u;
    }
    h[0]+=a;h[1]+=b;h[2]+=c;h[3]+=d;h[4]+=e;h[5]+=f;h[6]+=g;h[7]+=z;
}

static int module_digest(int fd,unsigned i,int stock){
    uint32_t state[8]={0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,
                       0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19};
    unsigned char buf[16384];
    size_t size=stock?mods[i].size:mods[i].end-mods[i].start;
    for(size_t pos=0;;){
        size_t n=size-pos<sizeof(buf)?size-pos:sizeof(buf);
        for(size_t got=0;got<n;){
            ssize_t r=read(fd,buf+got,n-got);
            if(r<0 && errno==EINTR) continue;
            if(r<=0) return 0;
            got+=r;
        }
        if(!stock && memcmp(buf,mods[i].start+pos,n)) return 0;
        pos+=n;
        size_t whole=n&~(size_t)63;
        for(size_t j=0;j<whole;j+=64) hash_block(state,buf+j);
        if(pos<size) continue;
        unsigned char tail[128]={0};
        size_t rem=n-whole, last=rem>=56?64:0;
        memcpy(tail,buf+whole,rem);
        tail[rem]=0x80;
        uint64_t bits=(uint64_t)size*8;
        for(unsigned j=0;j<8;j++) tail[last+63-j]=(unsigned char)(bits>>(8*j));
        hash_block(state,tail);
        if(last) hash_block(state,tail+64);
        break;
    }
    char hex[65];
    for(unsigned j=0;j<8;j++) snprintf(hex+8*j,9,"%08x",state[j]);
    return read(fd,buf,1)==0 && !strcmp(hex,stock?mods[i].stock_hash:mods[i].new_hash);
}
