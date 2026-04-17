cmake_minimum_required(VERSION 3.10)
project(tun2socks_helper)

add_library(tun2socks_helper SHARED tun2socks_helper.c)
target_link_libraries(tun2socks_helper log)
