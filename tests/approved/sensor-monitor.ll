; EspressoMachine Phase 2 LLVM IR
; Generated from TeaVM 0.12.0 optimized IR

@SensorMonitor_lastSample = global i32 0

declare void @__espressomachine_gpio_pinmode(i32 %pin, i32 %mode)
declare void @__espressomachine_gpio_digitalwrite(i32 %pin, i32 %value)
declare i32  @__espressomachine_gpio_analogread(i32 %pin)
declare void @__espressomachine_gpio_analogWrite(i32 %pin, i32 %value)
declare void @__espressomachine_delay_ms(i32 %ms)
declare void @__espressomachine_serial_begin(i32 %baud)
declare void @__espressomachine_serial_write(i32 %b)
declare void @__espressomachine_serial_print_int(i32 %n)
declare void @__espressomachine_serial_print_str(ptr addrspace(1) %s)
declare void @__espressomachine_serial_print_uint(i32 %n)
declare void @__espressomachine_serial_print_radix(i32 %n, i32 %radix, i32 %upper)

define void @SensorMonitor__init_(ptr %v0) {
BB0:
  br label %BB1
BB1:
  ret void
}

define i32 @SensorMonitor_scaled(i32 %v1) {
BB0:
  br label %BB1
BB1:
  %v2 = add i32 %v1, %v1
  ret i32 %v2
}

define void @SensorMonitor_main() {
BB0:
  br label %BB1
BB1:
  %v1 = add i32 0, 9600
  store volatile i8 0, ptr inttoptr (i16 197 to ptr)
  store volatile i8 103, ptr inttoptr (i16 196 to ptr)
  store volatile i8 24, ptr inttoptr (i16 193 to ptr)
  store volatile i8 6, ptr inttoptr (i16 194 to ptr)
  %v4 = add i32 0, 13
  %v2 = add i32 0, 1
  %_t0 = load volatile i8, ptr inttoptr (i16 36 to ptr)
  %_t1 = or i8 %_t0, 32
  store volatile i8 %_t1, ptr inttoptr (i16 36 to ptr)
  %v5 = getelementptr i8, ptr addrspace(1) @espressomachine_string_0, i32 0
  call void @__espressomachine_serial_print_str(ptr addrspace(1) @espressomachine_string_0)
  call void @__espressomachine_serial_write(i32 13)
  call void @__espressomachine_serial_write(i32 10)
  br label %BB5
BB2:
  %v28 = add i32 0, 1
  %v29 = sub i32 %v27, 1
  %cond2 = icmp ne i32 %v27, 1
  br i1 %cond2, label %BB6, label %BB7
BB3:
  %v32 = add i32 0, 0
  br label %BB4
BB4:
  %v33 = phi i32 [ %v30, %BB6 ], [ %v31, %BB7 ], [ 0, %BB3 ]
  %v34 = getelementptr i8, ptr addrspace(1) @espressomachine_string_1, i32 0
  %v43 = add i32 %v7, %v7
  %v40 = load i32, ptr @SensorMonitor_lastSample
  call void @__espressomachine_serial_print_str(ptr addrspace(1) @espressomachine_string_2)
  call void @__espressomachine_serial_print_int(i32 %v43)
  call void @__espressomachine_serial_print_str(ptr addrspace(1) @espressomachine_string_3)
  call void @__espressomachine_serial_print_int(i32 %v40)
  call void @__espressomachine_serial_print_str(ptr addrspace(1) @espressomachine_string_4)
  call void @__espressomachine_serial_print_int(i32 %v33)
  call void @__espressomachine_serial_print_str(ptr addrspace(1) @espressomachine_string_5)
  %v42 = add i32 0, 1000
  call void @__espressomachine_delay_ms(i32 1000)
  br label %BB5
BB5:
  %v6 = add i32 0, 0
  %v7 = call i32 @__espressomachine_gpio_analogread(i32 0)
  %v8 = sitofp i32 %v7 to float
  %v9 = fadd float 0.0, 0x4014000000000000
  %v10 = fmul float %v8, %v9
  %v11 = fadd float 0.0, 0x408FF80000000000
  %v12 = fdiv float %v10, %v11
  %v13 = fadd float 0.0, 0x406FE00000000000
  %v14 = fmul float %v12, %v13
  %v15 = fadd float 0.0, 0x4014000000000000
  %v16 = fdiv float %v14, %v15
  %v17 = fptosi float %v16 to i32
  %v18 = add i32 0, 13
  call void @__espressomachine_gpio_analogWrite(i32 13, i32 %v17)
  %v19 = getelementptr i8, ptr addrspace(1) @espressomachine_string_6, i32 0
  %v24 = fptosi float %v12 to i32
  call void @__espressomachine_serial_print_str(ptr addrspace(1) @espressomachine_string_7)
  call void @__espressomachine_serial_print_int(i32 %v7)
  call void @__espressomachine_serial_print_str(ptr addrspace(1) @espressomachine_string_8)
  call void @__espressomachine_serial_print_int(i32 %v24)
  call void @__espressomachine_serial_print_str(ptr addrspace(1) @espressomachine_string_9)
  call void @__espressomachine_serial_print_int(i32 %v17)
  call void @__espressomachine_serial_print_str(ptr addrspace(1) @espressomachine_string_5)
  %v26 = add i32 0, 3
  %v27 = srem i32 %v7, 3
  %cond3 = icmp ne i32 %v27, 0
  br i1 %cond3, label %BB2, label %BB3
BB6:
  %v30 = add i32 0, 255
  br label %BB4
BB7:
  %v31 = add i32 0, 128
  br label %BB4
}

@espressomachine_string_0 = private unnamed_addr addrspace(1) constant [31 x i8] c"=== Sensor Monitor Started ===\00"
@espressomachine_string_1 = private unnamed_addr addrspace(1) constant [17 x i8] c"c=%d,f=%d,a=%d\0D\0A\00"
@espressomachine_string_2 = private unnamed_addr addrspace(1) constant [3 x i8] c"c=\00"
@espressomachine_string_3 = private unnamed_addr addrspace(1) constant [4 x i8] c",f=\00"
@espressomachine_string_4 = private unnamed_addr addrspace(1) constant [4 x i8] c",a=\00"
@espressomachine_string_5 = private unnamed_addr addrspace(1) constant [3 x i8] c"\0D\0A\00"
@espressomachine_string_6 = private unnamed_addr addrspace(1) constant [24 x i8] c"Sensor:%d,V:%d,PWM:%d\0D\0A\00"
@espressomachine_string_7 = private unnamed_addr addrspace(1) constant [8 x i8] c"Sensor:\00"
@espressomachine_string_8 = private unnamed_addr addrspace(1) constant [4 x i8] c",V:\00"
@espressomachine_string_9 = private unnamed_addr addrspace(1) constant [6 x i8] c",PWM:\00"

