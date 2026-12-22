// Read the current operating frequency via Wireless Extensions on API 17.
extern int socket(int, int, int);
extern int close(int);
extern int ioctl(int, int, ...);
static int current_mhz(int index) {
    struct {char name[16]; int mantissa; short exponent; unsigned char pad[10];} req = {{0},0,0,{0}};
    if (index <= 0) return 0;
    // The group interface is created anew for every connection. Resolve its
    // actual Linux name with SIOCGIFNAME before querying Wireless Extensions.
    req.mantissa=index;
    int s=socket(2,2,0);
    if (s < 0) return 0;
    int r=ioctl(s,0x8910,&req);
    if (r==0) {
        req.mantissa=0;
        req.exponent=0;
        r=ioctl(s,0x8B05,&req);
    }
    close(s);
    if (r<0) return 0;
    int m=req.mantissa, e=req.exponent;
    if (e==0 && m>=1 && m<=13) return 2407+5*m;
    if (m<=0 || e<0 || e>9) return 0;
    while (e<6 && m>=10000) { m/=10; e++; }
    while (e>6 && m<1000) { m*=10; e--; }
    return m>=2412 && m<=2472 && (m-2407)%5==0 ? m : 0;
}
__attribute__((visibility("default"))) int
Java_io_github_gcbond_openhc_platform_usb_HaokeUsb_currentMhz(void *env,void *type,int index){
    (void)env;(void)type;
    return current_mhz(index);
}
#ifdef TEST_FREQ
extern int printf(const char*,...);
extern unsigned if_nametoindex(const char *);
int main(void){printf("wlan0=%d p2p0=%d\n",current_mhz(if_nametoindex("wlan0")),current_mhz(if_nametoindex("p2p0")));return 0;}
#endif
