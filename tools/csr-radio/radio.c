// Independent classic Bluetooth RFCOMM bridge. Android passes a user-approved USB fd.
#define _GNU_SOURCE
#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <signal.h>
#include <stddef.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <linux/usbdevice_fs.h>
#include "btstack_memory.h"
#include "btstack_event.h"
#include "hci.h"
#include "l2cap.h"
#include "classic/rfcomm.h"
#include "classic/sdp_server.h"
#include "classic/sdp_client.h"
#include "classic/sdp_client_rfcomm.h"
#include "classic/spp_server.h"
#include "btstack_run_loop_posix.h"
#include "classic/btstack_link_key_db_memory.h"

static int usb=-1, client=-1, bench, working;
static unsigned iface;
static btstack_data_source_t usb_source, client_source;
static btstack_packet_callback_registration_t hci_events;
static void (*receive_packet)(uint8_t,uint8_t *,uint16_t);
static struct usbdevfs_urb events, acl;
static uint8_t ebuf[272], abuf[2064];
static bd_addr_t peer, confirm_addr;
static int peer_set, confirm;
static int approved;
typedef struct {
    uint8_t record[256], registered, opened, closing;
    uint16_t cid, mtu;
    unsigned queued;
    uint8_t tx[65536];
} Port;
static Port channels[2];
static int command(void *data,int size){
    struct usbdevfs_ctrltransfer t={0x20,0,0,0,(uint16_t)size,800,data};
    return ioctl(usb,USBDEVFS_CONTROL,&t);
}
static void stop(int code){
    if(usb>=0){
        // Restore standby on the external controller only. Never reset the USB bus.
        uint8_t reset[]={3,12,0};
        command(reset,3);
        ioctl(usb,USBDEVFS_RELEASEINTERFACE,&iface);
        close(usb);
    }
    exit(code);
}
static void fatal(const char *what){
    fprintf(stderr,"CSR %s error=%d\n",what,errno);
    stop(2);
}
static void transfer(void *ptr,int len,int sending){
    uint8_t *p=ptr;
    while(len>0){
        int n=sending?write(client,p,len):read(client,p,len);
        if(n<0&&errno==EINTR)continue;
        if(n<=0)stop(0);
        p+=n;len-=n;
    }
}
static void emit(int type,int port,void *bytes,int length){
    if(bench)return;
    uint8_t header[]={type,port,length>>8,length&255};
    transfer(header,4,1);transfer(bytes,length,1);
}
// The helper's working directory is private to OpenHC. Keep only the last
// authenticated bond. Never send bond material to the UI, logs or backup.
static bd_addr_t local;
static btstack_link_key_db_t bonds;
static const btstack_link_key_db_t *memory;
typedef struct {
    bd_addr_t adapter, phone;
    uint8_t kind;
    link_key_t key;
} Bond;
static int authenticated_type(int type){
    return type==AUTHENTICATED_COMBINATION_KEY_GENERATED_FROM_P192 ||
           type==AUTHENTICATED_COMBINATION_KEY_GENERATED_FROM_P256;
}
static void local_address(bd_addr_t address){
    memcpy(local,address,6);memory->set_local_bd_addr(address);
}
static int read_bond(bd_addr_t phone,Bond *saved){
    int fd=open("last.bond",O_RDONLY|O_NOFOLLOW|O_CLOEXEC);
    if(fd<0)return 0;
    struct stat st;
    int ok=!fstat(fd,&st) && S_ISREG(st.st_mode) && st.st_uid==getuid() && !(st.st_mode&077)
        && st.st_size==sizeof(*saved) && read(fd,saved,sizeof(*saved))==sizeof(*saved)
        && authenticated_type(saved->kind) && !memcmp(local,saved->adapter,6) &&
        !memcmp(phone,saved->phone,6) && !btstack_is_null(saved->key,LINK_KEY_LEN);
    close(fd);return ok;
}
static int load_bond(bd_addr_t phone,link_key_t key,link_key_type_t *kind){
    if(peer_set && memcmp(peer,phone,6))return 0;
    if(memory->get_link_key(phone,key,kind))return 1;
    Bond b;
    int ok=read_bond(phone,&b);
    if(ok){
        memcpy(key,b.key,LINK_KEY_LEN);
        if(kind)*kind=(link_key_type_t)b.kind;
        emit('K',1,NULL,0);
    }
    explicit_bzero(&b,sizeof(b));
    return ok;
}
static void save_bond(bd_addr_t phone,link_key_t key,link_key_type_t kind){
    memory->put_link_key(phone,key,kind);
    if(!approved || memcmp(phone,confirm_addr,6) || (peer_set && memcmp(peer,phone,6))
            || !authenticated_type(kind) || btstack_is_null(key,LINK_KEY_LEN))return;
    approved=0;
    Bond b;
    memcpy(b.adapter,local,6);memcpy(b.phone,phone,6);b.kind=kind;memcpy(b.key,key,LINK_KEY_LEN);
    int fd=open("pending.bond",O_WRONLY|O_CREAT|O_TRUNC|O_NOFOLLOW|O_CLOEXEC,0600);
    int ok=fd>=0 && write(fd,&b,sizeof(b))==sizeof(b) && !fsync(fd);
    if(fd>=0 && close(fd))ok=0;
    if(!ok || rename("pending.bond","last.bond")){
        unlink("pending.bond");emit('K',3,NULL,0);
    }else emit('K',2,NULL,0);
    explicit_bzero(&b,sizeof(b));
}
static void delete_bond(bd_addr_t phone){
    memory->delete_link_key(phone);
    Bond b;
    if(read_bond(phone,&b) && !unlink("last.bond"))emit('K',4,NULL,0);
    explicit_bzero(&b,sizeof(b));
}
static int get_fd(const char *name){
    struct sockaddr_un addr={.sun_family=AF_UNIX};
    if(strlen(name)>90)return -1;
    strcpy(addr.sun_path+1,name);
    client=socket(AF_UNIX,SOCK_STREAM,0);
    if(client<0||connect(client,(void*)&addr,offsetof(struct sockaddr_un,sun_path)+1+strlen(name)))return -1;
    struct ucred cred; socklen_t size=sizeof(cred);
    if(getsockopt(client,SOL_SOCKET,SO_PEERCRED,&cred,&size)||cred.uid!=getuid())return -1;
    char data, ancillary[CMSG_SPACE(sizeof(int))];
    struct iovec io={&data,1};
    struct msghdr msg={.msg_iov=&io,.msg_iovlen=1,.msg_control=ancillary,.msg_controllen=sizeof(ancillary)};
    if(recvmsg(client,&msg,0)!=1||data!='U')return -1;
    struct cmsghdr *c=CMSG_FIRSTHDR(&msg);
    if(!c||c->cmsg_level!=SOL_SOCKET||c->cmsg_type!=SCM_RIGHTS||c->cmsg_len!=CMSG_LEN(sizeof(int)))return -1;
    int fd;
    memcpy(&fd,CMSG_DATA(c),sizeof(fd));
    return fd;
}
static void usb_ready(btstack_data_source_t *unused,btstack_data_source_callback_type_t why){
    struct usbdevfs_urb *u=NULL;
    if(ioctl(usb,USBDEVFS_REAPURBNDELAY,&u)<0){
        if(errno==EAGAIN||errno==EINTR)return;
        fatal("reap");
    }
    if((u!=&events&&u!=&acl)||u->status)fatal("urb");
    uint8_t *b=u->buffer;
    int n=u->actual_length;
    if(u==&events && n>=2 && n==2+b[1])receive_packet(HCI_EVENT_PACKET,b,n);
    else if(u==&acl && n>=4 && n==4+little_endian_read_16(b,2))receive_packet(HCI_ACL_DATA_PACKET,b,n);
    else if(n)fatal("framing");
    if(ioctl(usb,USBDEVFS_SUBMITURB,u)<0)fatal("resubmit");
}
static void observe(btstack_data_source_t *s,int fd,int mode,void (*handler)(btstack_data_source_t *,btstack_data_source_callback_type_t)){
    btstack_run_loop_set_data_source_fd(s,fd);
    btstack_run_loop_set_data_source_handler(s,handler);
    btstack_run_loop_enable_data_source_callbacks(s,mode);
    btstack_run_loop_add_data_source(s);
}
static int start_io(void){
    events.type=USBDEVFS_URB_TYPE_INTERRUPT;events.endpoint=0x81;
    events.buffer=ebuf+16;events.buffer_length=256;
    acl.type=USBDEVFS_URB_TYPE_BULK;acl.endpoint=0x82;
    acl.buffer=abuf+16;acl.buffer_length=2048;
    if(ioctl(usb,USBDEVFS_SUBMITURB,&events)<0||ioctl(usb,USBDEVFS_SUBMITURB,&acl)<0)fatal("submit");
    observe(&usb_source,usb,DATA_SOURCE_CALLBACK_WRITE,usb_ready);
    return 0;
}
static int send_packet(uint8_t type,uint8_t *b,int n){
    struct usbdevfs_bulktransfer bulk={2,n,1000,b};
    int count=type==HCI_COMMAND_DATA_PACKET?command(b,n):ioctl(usb,USBDEVFS_BULK,&bulk);
    if(count!=n)fatal("send");
    return 0;
}
static void handler(void (*fn)(uint8_t,uint8_t *,uint16_t)){receive_packet=fn;}
static void init(const void *cfg){}
static int finish(void){return 0;}
static const hci_transport_t transport={.name="USB",.init=init,.open=start_io,.close=finish,
    .register_packet_handler=handler,.send_packet=send_packet};
static void packet(uint8_t type,uint16_t cid,uint8_t *data,uint16_t size);
// Only dial the selected phone's advertised control service or the auth
// channel that HiCar itself returned. Never guess other RFCOMM services.
static int query_port=-1, found_channel;
static uint8_t service_uuid[16];
static void dial_channel(int i,int channel){
    Port *p=&channels[i];
    if(channel<1 || channel>30 || p->cid || p->registered || p->closing ||
        rfcomm_create_channel(packet,peer,channel,&p->cid)){
        emit('E',i,NULL,0);
    }
}
static void sdp_result(uint8_t type,uint16_t cid,uint8_t *event,uint16_t length){
    if(type!=HCI_EVENT_PACKET || query_port<0)return;
    switch(hci_event_packet_get_type(event)){
        case SDP_EVENT_QUERY_RFCOMM_SERVICE:
            if(!found_channel)found_channel=sdp_event_query_rfcomm_service_get_rfcomm_channel(event);
            break;
        case SDP_EVENT_QUERY_COMPLETE:{
            int i=query_port;query_port=-1;
            if(sdp_event_query_complete_get_status(event)||!found_channel)emit('E',i,NULL,0);
            else dial_channel(i,found_channel);
            break;
        }
    }
}
static void dial_phone(int i,uint8_t *request){
    if((peer_set && memcmp(peer,request,6)) || query_port>=0 || channels[i].cid ||
       channels[i].registered || (i && !channels[0].opened)){
        emit('E',i,NULL,0);return;
    }
    memcpy(peer,request,6);peer_set=1;
    if(i && request[6]){dial_channel(i,request[6]);return;}
    memcpy(service_uuid,request+7,16);
    found_channel=0;query_port=i;
    int status=i ? sdp_client_query_rfcomm_channel_and_name_for_uuid128(sdp_result,peer,service_uuid)
                 : sdp_client_query_rfcomm_channel_and_name_for_uuid(sdp_result,peer,0xfe35);
    if(status){query_port=-1;emit('E',i,NULL,0);}
}
static void listen_port(int i,uint8_t *uuid){
    Port *p=channels+i;
    if(p->registered||p->cid)fatal("port busy");
    spp_create_custom_sdp_record(p->record,0x10010+i,uuid,7+i,i?"OpenHC-Auth":"OpenHC");
    if(rfcomm_register_service(packet,7+i,990)||sdp_register_service(p->record))fatal("register");
    p->registered=1;
    emit('L',i,NULL,0);
}
static void unlisten(int i){
    Port *p=channels+i;
    if(!p->registered)return;
    sdp_unregister_service(0x10010+i);
    rfcomm_unregister_service(7+i);
    p->registered=0;
}
static int index_of(uint16_t cid){
    if(cid)for(int i=0;i<2;i++)if(channels[i].cid==cid)return i;
    return -1;
}
static void packet(uint8_t type,uint16_t cid,uint8_t *data,uint16_t size){
    int i; Port *p; bd_addr_t address;
    if(type==RFCOMM_DATA_PACKET){
        i=index_of(cid);if(i>=0)emit('D',i,data,size);
        return;
    }
    if(type!=HCI_EVENT_PACKET)return;
    switch(hci_event_packet_get_type(data)){
    case BTSTACK_EVENT_STATE:
        if(btstack_event_state_get_state(data)!=HCI_STATE_WORKING||working)return;
        working=1;
        gap_local_bd_addr(address);
        if(bench){
            uint8_t uuid[16]={0x67,0x42,0x11,0x58,0x02,0x10,0x40,0x10,0x80,0x98,0x16,0x62,0x1a,0,0,1};
            listen_port(0,uuid);uuid[15]=2;listen_port(1,uuid);
            printf("CSR working; two distinct RFCOMM services registered: 7 + 8; SDP ready\n");
            unlisten(1);unlisten(0);stop(0);
        }
        emit('R',0,address,6);
        break;
    case HCI_EVENT_USER_CONFIRMATION_REQUEST:{
        hci_event_user_confirmation_request_get_bd_addr(data,address);
        if(confirm||(peer_set&&memcmp(address,peer,6))){gap_ssp_confirmation_negative(address);break;}
        memcpy(confirm_addr,address,6);confirm=1;approved=0;
        uint8_t code[4];big_endian_store_32(code,0,hci_event_user_confirmation_request_get_numeric_value(data));
        emit('P',0,code,4);break;
    }
    case HCI_EVENT_PIN_CODE_REQUEST:
        hci_event_pin_code_request_get_bd_addr(data,address);
        gap_pin_code_negative(address);break;
    case RFCOMM_EVENT_INCOMING_CONNECTION:
        cid=rfcomm_event_incoming_connection_get_rfcomm_cid(data);
        i=rfcomm_event_incoming_connection_get_server_channel(data)-7;
        rfcomm_event_incoming_connection_get_bd_addr(data,address);
        if(i<0||i>1||!channels[i].registered||channels[i].cid||(peer_set&&memcmp(address,peer,6))){
            rfcomm_decline_connection(cid);break;
        }
        memcpy(peer,address,6);peer_set=1;
        channels[i].cid=cid;rfcomm_accept_connection(cid);
        break;
    case RFCOMM_EVENT_CHANNEL_OPENED:
        i=index_of(rfcomm_event_channel_opened_get_rfcomm_cid(data));if(i<0)break;
        p=channels+i;
        if(rfcomm_event_channel_opened_get_status(data)){p->cid=0;emit('E',i,NULL,0);break;}
        p->mtu=rfcomm_event_channel_opened_get_max_frame_size(data);
        p->opened=1;emit('A',i,peer,6);break;
    case RFCOMM_EVENT_CAN_SEND_NOW:{
        i=index_of(rfcomm_event_can_send_now_get_rfcomm_cid(data));if(i<0)break;
        p=channels+i;
        if(!p->opened||!p->queued)break;
        unsigned n=p->queued<p->mtu?p->queued:p->mtu;
        if(!n||rfcomm_send(p->cid,p->tx,n))fatal("rfcomm send");
        p->queued-=n;memmove(p->tx,p->tx+n,p->queued);
        if(p->queued)rfcomm_request_can_send_now_event(p->cid);
        else if(p->closing)rfcomm_disconnect(p->cid);
        break;
    }
    case RFCOMM_EVENT_CHANNEL_CLOSED:
        i=index_of(rfcomm_event_channel_closed_get_rfcomm_cid(data));if(i<0)break;
        p=channels+i;
        p->cid=p->queued=p->opened=p->closing=0;
        emit('C',i,NULL,0);break;
    }
}
static void inbound(btstack_data_source_t *src,btstack_data_source_callback_type_t why){
    uint8_t header[4],uuid[16];
    transfer(header,4,0);
    int i=header[1],n=big_endian_read_16(header,2);
    if(i>1||!working)fatal("frame");
    Port *p=channels+i;
    switch(header[0]){
    case 'B':{
        uint8_t request[23];
        if(n!=sizeof(request))fatal("dial request");
        transfer(request,n,0);dial_phone(i,request);
        break;
    }
    case 'L':
        if(n!=16)fatal("uuid");
        transfer(uuid,16,0);listen_port(i,uuid);
        gap_connectable_control(1);
        break;
    case 'D':
        if(!n||p->queued+n>sizeof(p->tx))fatal("queue");
        transfer(p->tx+p->queued,n,0);
        if(p->opened&&!p->closing){
            p->queued+=n;
            if(p->queued==n)rfcomm_request_can_send_now_event(p->cid);
        }
        break;
    case 'U': unlisten(i);break;
    case 'C':
        p->closing=1;
        if(p->cid&&!p->queued)rfcomm_disconnect(p->cid);
        break;
    case 'Y':case 'N':
        if(confirm){
            confirm=0;
            approved=header[0]=='Y';
            if(approved)gap_ssp_confirmation_response(confirm_addr);
            else gap_ssp_confirmation_negative(confirm_addr);
        }
        break;
    case 'Q':stop(0);break;
    default:fatal("opcode");
    }
}
static void timeout_init(btstack_timer_source_t *ts){
    if(!working)fatal("startup timeout");
}
int main(int argc,char **argv){
    if(argc!=2)return 2;
    signal(SIGPIPE,SIG_IGN);
    bench=strncmp(argv[1],"/dev/bus/usb/",13)==0;
    usb=bench?open(argv[1],O_RDWR):get_fd(argv[1]);
    if(usb<0)return 3;
    uint8_t d[18];
    if(lseek(usb,0,SEEK_SET)<0||read(usb,d,18)!=18||little_endian_read_16(d,8)!=0x0a12||
        little_endian_read_16(d,10)!=1||d[4]!=0xe0||d[5]!=1||d[6]!=1)return 4;
    if(ioctl(usb,USBDEVFS_CLAIMINTERFACE,&iface)<0)return 5;
    if(!bench){
        struct timeval timeout={3,0};
        setsockopt(client,SOL_SOCKET,SO_RCVTIMEO,&timeout,sizeof(timeout));
        setsockopt(client,SOL_SOCKET,SO_SNDTIMEO,&timeout,sizeof(timeout));
    }
    btstack_memory_init();
    btstack_run_loop_init(btstack_run_loop_posix_get_instance());
    if(!bench)observe(&client_source,client,DATA_SOURCE_CALLBACK_READ,inbound);
    hci_init(&transport,NULL);
    memory=btstack_link_key_db_memory_instance();
    bonds=*memory;
    if(!bench){
        struct stat directory;
        // Android 4.2 getDir(MODE_PRIVATE) grants the app's own group write access.
        if(stat(".",&directory)||directory.st_uid!=getuid()||directory.st_gid!=getgid()||
                (directory.st_mode&0002))stop(7);
        umask(0077);
        if(mkdir("private",0700) && errno!=EEXIST)stop(7);
        if(lstat("private",&directory)||!S_ISDIR(directory.st_mode)||directory.st_uid!=getuid()||
                (directory.st_mode&0077)||chdir("private"))stop(7);
        bonds.set_local_bd_addr=local_address;
        bonds.get_link_key=load_bond;
        bonds.put_link_key=save_bond;
        bonds.delete_link_key=delete_bond;
    }
    hci_set_link_key_db(&bonds);
    hci_events.callback=packet;hci_add_event_handler(&hci_events);
    l2cap_init();rfcomm_init();sdp_init();sdp_client_init();
    gap_set_local_name("OpenHC USB");
    gap_set_class_of_device(0x200408);
    gap_ssp_set_io_capability(SSP_IO_CAPABILITY_DISPLAY_YES_NO);
    gap_ssp_set_auto_accept(0);
    gap_ssp_set_authentication_requirement(SSP_IO_AUTHREQ_MITM_PROTECTION_REQUIRED_GENERAL_BONDING);
    gap_set_bondable_mode(!bench);
    gap_connectable_control(0);gap_discoverable_control(0);
    rfcomm_set_required_security_level(LEVEL_0);
    static btstack_timer_source_t timer;
    btstack_run_loop_set_timer_handler(&timer,timeout_init);
    btstack_run_loop_set_timer(&timer,8500);btstack_run_loop_add_timer(&timer);
    if(hci_power_control(HCI_POWER_ON))fatal("power");
    btstack_run_loop_execute();
    stop(0);
}
