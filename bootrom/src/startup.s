.setcpu "6502"
.export reset, nmi, irq, __STARTUP__ : absolute = 1
.import _main, copydata, zerobss
.import _frame_counter, _update_ready, _update_address, _update_text
.importzp sp

.segment "HEADER"
.byte "NES", $1A, 1, 1, 0, 0 ; mapper 0, horizontal mirroring, no battery/trainer
.res 8, 0

.segment "STARTUP"
reset:
    sei
    cld
    ldx #$FF
    txs
    inx
    stx $2000
    stx $2001
    stx $4010
    stx $4015
    lda #$40
    sta $4017
    bit $2002
@first_vblank:
    bit $2002
    bpl @first_vblank
@second_vblank:
    bit $2002
    bpl @second_vblank
    lda #<$0800
    sta sp
    lda #>$0800
    sta sp+1
    jsr zerobss
    jsr copydata
    jsr _main
@halt:
    jmp @halt

.segment "CODE"
; No C runtime calls or shared zero-page temporaries from NMI. At most one
; 28-character row is transferred each vblank; the main loop publishes ready last.
nmi:
    pha
    txa
    pha
    tya
    pha
    lda _update_ready
    beq @scroll
    bit $2002
    lda _update_address+1
    sta $2006
    lda _update_address
    sta $2006
    ldx #0
@copy:
    lda _update_text,x
    sta $2007
    inx
    cpx #28
    bne @copy
    lda #0
    sta _update_ready
@scroll:
    bit $2002
    lda #0
    sta $2005
    sta $2005
    lda #$80
    sta $2000
    inc _frame_counter
    pla
    tay
    pla
    tax
    pla
irq:
    rti

.segment "VECTORS"
.word nmi, reset, irq

.segment "CHARS"
.incbin "font.chr"
