cmake_minimum_required(VERSION 3.22.1)

project("riq_quickjs_interrupt")

add_library(${CMAKE_PROJECT_NAME} SHARED
        quickjs_interrupt.c)

target_link_libraries(${CMAKE_PROJECT_NAME}
        dl
        log)
