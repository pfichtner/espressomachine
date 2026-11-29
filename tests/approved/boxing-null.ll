; EspressoMachine Phase 2 LLVM IR
; Generated from TeaVM 0.12.0 optimized IR

declare void @__espressomachine_gpio_pinmode(i32 %pin, i32 %mode)
declare void @__espressomachine_gpio_digitalwrite(i32 %pin, i32 %value)
declare void @__espressomachine_delay_ms(i32 %ms)
declare void @__espressomachine_serial_begin(i32 %baud)
declare void @__espressomachine_serial_write(i32 %b)
declare void @__espressomachine_serial_print_int(i32 %n)
declare void @__espressomachine_serial_print_str(ptr addrspace(1) %s)
declare void @__espressomachine_serial_print_uint(i32 %n)
declare void @__espressomachine_serial_print_radix(i32 %n, i32 %radix, i32 %upper)


define void @BoxingNull__init_(ptr %v0) {
BB0:
  br label %BB1
BB1:
  ret void
}

define void @BoxingNull_use(ptr %v1) {
BB0:
  br label %BB1
BB1:
  %v2 = getelementptr i8, ptr addrspace(1) @espressomachine_string_0, i32 0
  call void @__espressomachine_serial_print_str(ptr addrspace(1) @espressomachine_string_0)
  ret void
}

define void @BoxingNull_main() {
BB0:
  br label %BB1
BB1:
   %v1 = inttoptr i32 0 to ptr
  call void @BoxingNull_use(ptr %v1)
  %v4 = add i32 0, 7
  %v5 = getelementptr i8, ptr addrspace(1) @espressomachine_string_1, i32 0
  call void @__espressomachine_serial_print_str(ptr addrspace(1) @espressomachine_string_2)
  call void @__espressomachine_serial_print_int(i32 7)
  call void @__espressomachine_serial_print_str(ptr addrspace(1) @espressomachine_string_3)
  %v8 = add i32 0, 9
   %bn0 = inttoptr i32 0 to ptr
  %v9 = getelementptr i8, ptr addrspace(1) @espressomachine_string_4, i32 0
  call void @__espressomachine_serial_print_str(ptr addrspace(1) @espressomachine_string_5)
  call void @__espressomachine_serial_print_int(i32 9)
  call void @__espressomachine_serial_print_str(ptr addrspace(1) @espressomachine_string_3)
  call void @BoxingNull_use(ptr %bn0)
  ret void
}

@espressomachine_string_0 = private unnamed_addr addrspace(1) constant [2 x i8] c"x\00"
@espressomachine_string_1 = private unnamed_addr addrspace(1) constant [7 x i8] c"a=%d\0D\0A\00"
@espressomachine_string_2 = private unnamed_addr addrspace(1) constant [3 x i8] c"a=\00"
@espressomachine_string_3 = private unnamed_addr addrspace(1) constant [3 x i8] c"\0D\0A\00"
@espressomachine_string_4 = private unnamed_addr addrspace(1) constant [7 x i8] c"b=%d\0D\0A\00"
@espressomachine_string_5 = private unnamed_addr addrspace(1) constant [3 x i8] c"b=\00"

