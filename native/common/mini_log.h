#pragma once

#include <android/log.h>

#ifndef LSPN_LOG_TAG
#define LSPN_LOG_TAG "LSPosed-NG"
#endif

#if defined(LSPN_SILENT_LOG)
#define LOGD(...) ((void)0)
#define LOGI(...) ((void)0)
#define LOGW(...) ((void)0)
#define LOGE(...) ((void)0)
#else
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LSPN_LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LSPN_LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LSPN_LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LSPN_LOG_TAG, __VA_ARGS__)
#endif
