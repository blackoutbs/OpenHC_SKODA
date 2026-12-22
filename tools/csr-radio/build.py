"""Build standalone USB RFCOMM server with Zig 0.13 and BlueKitchen BTstack v1.6.2."""
import sys, subprocess, pathlib, os
here = pathlib.Path(__file__).resolve().parent
bt, zig, out = [pathlib.Path(x).resolve() for x in sys.argv[1:]]
assert subprocess.check_output(['git','-C',str(bt),'rev-parse','HEAD'],text=True).strip() == '565100c1cae73dc1c5f9b239953dbdd14ae283d3'
src = ['ad_parser','btstack_memory','btstack_linked_list','btstack_memory_pool','btstack_run_loop','btstack_util',
       'hci','hci_cmd','hci_dump','hci_event','hci_event_builder','l2cap','l2cap_signaling',
       'classic/sdp_util','classic/sdp_client','classic/sdp_client_rfcomm','classic/spp_server','classic/rfcomm','classic/sdp_server','classic/btstack_link_key_db_memory']
files = [bt/'src'/(n+'.c') for n in src]+[bt/'platform/posix/btstack_run_loop_posix.c']
cmd=[zig,'cc','-target','arm-linux-musleabi','-mcpu=cortex_a7','-static','-s','-Os','-ffunction-sections','-fdata-sections','-Wl,--gc-sections','-I',here,'-I',bt/'src','-I',bt/'platform/posix','-o',out]
subprocess.run(cmd+files+[here/'radio.c'],check=True)
