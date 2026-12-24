#ifndef MYRV_FREESTANDING_STDLIB_H
#define MYRV_FREESTANDING_STDLIB_H
#include <stddef.h>
void *malloc(size_t size);
void  free(void *ptr);
void  exit(int status);
#endif
