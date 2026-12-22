cmake_minimum_required(VERSION 3.10)
project(haokeusb C)
add_library(haokeusb SHARED haoke_usb.c haoke_wifi.c)
