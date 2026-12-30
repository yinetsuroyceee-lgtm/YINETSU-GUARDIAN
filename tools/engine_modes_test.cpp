// Host side test for every scan mode of the Yinetsu memory engine.
//
// It runs the same native_engine.cpp that ships inside the target APK and
// checks the modes that the smoke test does not touch: group, AoB, text,
// pointer, range and XOR.
//
// Build:
//   g++ -std=c++17 -O2 -pthread -fno-stack-protector -I app/src/main/cpp \
//       -o /tmp/modes tools/engine_modes_test.cpp app/src/main/cpp/native_engine.cpp \
//       /tmp/time_hooks_stub.cpp
#include "native_engine.h"
#include <cstdio>
#include <cstring>
#include <unistd.h>
#include <sys/mman.h>
using namespace yinetsu;
static int failures = 0;
static bool has(const std::vector<ScanHit>& hits, const void* p){
    uint64_t a=(uint64_t)(uintptr_t)p;
    for(const ScanHit& h:hits) if(h.address==a) return true;
    return false;
}
int main(){
    MemoryEngine& e=MemoryEngine::instance();
    AccessResult r;
    int pid=getpid();
    const size_t k=1<<20;
    uint8_t* block=(uint8_t*)mmap(nullptr,k,PROT_READ|PROT_WRITE,MAP_PRIVATE|MAP_ANONYMOUS,-1,0);
    memset(block,0,k);
    uint32_t g1=0x11112222, g2=0x33333333;
    memcpy(block+0x1000,&g1,4); memcpy(block+0x1010,&g2,4);
    uint8_t pat[6]={0xDE,0xAD,0xBE,0xEF,0x00,0x11};
    memcpy(block+0x2000,pat,6);
    const char* txt="YINETSU-ROCK";
    memcpy(block+0x3000,txt,strlen(txt));
    uint32_t target=0xCAFEBABE; uint64_t* ptrSlot=(uint64_t*)(block+0x4000);
    *ptrSlot=(uint64_t)(uintptr_t)&target;
    char spec[512];
    uint64_t from=(uint64_t)(uintptr_t)block, to=from+k;
    // group
    snprintf(spec,sizeof(spec),"mode=group;type=dword;values=286335522,858993459;groupSize=64;regions=all;from=%llu;to=%llu;limit=50",
             (unsigned long long)from,(unsigned long long)to);
    auto g=e.scanSpec(pid,spec,50,&r);
    bool gok=has(g,block+0x1000);
    printf("group    : status=%d hits=%zu hit=%s\n",(int)r.status,g.size(),gok?"FOUND":"MISSING");
    if(!gok) failures++;
    // aob
    snprintf(spec,sizeof(spec),"mode=aob;pattern=DE AD BE EF 00 11;regions=all;from=%llu;to=%llu;limit=50",
             (unsigned long long)from,(unsigned long long)to);
    auto a=e.scanSpec(pid,spec,50,&r);
    bool aok=has(a,block+0x2000);
    printf("aob      : status=%d hits=%zu hit=%s\n",(int)r.status,a.size(),aok?"FOUND":"MISSING");
    if(!aok) failures++;
    // text
    snprintf(spec,sizeof(spec),"mode=text;text=YINETSU-ROCK;encoding=utf8;regions=all;from=%llu;to=%llu;limit=50",
             (unsigned long long)from,(unsigned long long)to);
    auto t=e.scanSpec(pid,spec,50,&r);
    bool tok=has(t,block+0x3000);
    printf("text     : status=%d hits=%zu hit=%s\n",(int)r.status,t.size(),tok?"FOUND":"MISSING");
    if(!tok) failures++;
    // pointer
    snprintf(spec,sizeof(spec),"mode=pointer;targets=%llu;maxOffset=4096;regions=all;from=%llu;to=%llu;limit=50",
             (unsigned long long)(uintptr_t)&target,(unsigned long long)from,(unsigned long long)to);
    auto p=e.scanSpec(pid,spec,50,&r);
    bool pok=has(p,block+0x4000);
    printf("pointer  : status=%d hits=%zu hit=%s\n",(int)r.status,p.size(),pok?"FOUND":"MISSING");
    if(!pok) failures++;
    // range
    snprintf(spec,sizeof(spec),"mode=range;type=dword;min=286335522;max=286335522;regions=all;from=%llu;to=%llu;limit=50",
             (unsigned long long)from,(unsigned long long)to);
    auto rg=e.scanSpec(pid,spec,50,&r);
    bool rok=has(rg,block+0x1000);
    printf("range    : status=%d hits=%zu hit=%s\n",(int)r.status,rg.size(),rok?"FOUND":"MISSING");
    if(!rok) failures++;
    // xor
    uint32_t plain=0x12345678, enc=plain^0xABCD;
    memcpy(block+0x5000,&enc,4);
    snprintf(spec,sizeof(spec),"mode=exact;type=xor;xor=43981;value=305419896;regions=all;from=%llu;to=%llu;limit=50",
             (unsigned long long)from,(unsigned long long)to);
    auto x=e.scanSpec(pid,spec,50,&r);
    bool xok=has(x,block+0x5000);
    printf("xor      : status=%d hits=%zu hit=%s\n",(int)r.status,x.size(),xok?"FOUND":"MISSING");
    if(!xok) failures++;
    printf("== %s ==\n", failures==0?"ALL MODES OK":"MODE FAILURES");
    return failures?1:0;
}
