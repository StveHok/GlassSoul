package wtf.mahdi.glassesconnect.ui.companion;

/**
 * A cutout puppet with articulated joints. The two app illustrations share
 * registration points. Each piece samples its own outline from the original sheet.
 * The static underpainting is drawn once; none of the window, furniture or sky moves.
 */
abstract class WindowPuppet {
    final boolean night;
    WindowPuppet(boolean night) { this.night = night; }

    abstract void push();
    abstract void pop();
    abstract void joint(float angle, float x, float y);
    abstract void move(float dx, float dy);
    abstract void texture(String contour, float sourceX, float sourceY);
    abstract void flat(String contour, int color);
    abstract void oval(float cx, float cy, float rx, float ry, int color);
    // One cubic, filled down to its chord when width = 0.
    abstract void curve(int color, float width, float x, float y, float a, float b, float c, float d, float e, float f);
    abstract void reveal(float x, float y, float w, float h);
    abstract void backdrop();
    abstract void toy();

    private void part(String path) { texture(path, 0, 0); }

    private static final String CROWN =
            "M310 321 C294 278 316 246 348 204 Q349 185 363 182 Q360 168 396 148 L395 143 " +
            "Q397 138 406 141 Q402 128 426 121 Q428 111 445 110 L446 117 L461 111 " +
            "Q463 96 499 100 L499 109 L512 108 Q512 92 556 102 L558 112 L570 108 Q585 108 592 128 " +
            "Q620 123 624 150 Q636 141 643 169 Q652 168 662 188 L665 202 Q684 208 697 249 " +
            "Q708 278 708 325 Q740 363 757 371 Q770 386 727 388 Q729 396 702 395 " +
            "Q691 400 681 394 Q672 399 663 390 Q653 393 644 383 L638 389 " +
            "Q612 399 587 407 C567 440 514 431 529 479 Q505 470 499 446 L507 423 " +
            "L500 427 L500 433 L455 440 L452 427 Q387 420 365 388 L357 375 L341 383 L332 375 " +
            "Q317 381 310 375 Q295 375 294 369 Q275 364 271 352 Q269 346 278 345 Q297 338 310 321 Z";
    private static final String CURL =
            "M555 122 C606 43 467 34 479 92 C455 76 484 38 526 36 C585 28 620 96 569 126 L561 129 Z";
    private static final String TAIL =
            "M595 597 C630 638 694 604 688 563 C654 558 654 503 714 493 Q741 487 755 460 " +
            "C766 439 779 483 769 514 Q763 541 729 553 C706 561 742 644 659 674 " +
            "L650 688 L626 661 L598 629 Z";
    private static final String LEG_L =
            "M349 701 Q373 696 400 722 L389 763 L388 781 L379 802 C386 853 315 864 319 807 " +
            "L318 795 Q311 788 323 780 L326 766 Q320 752 331 747 Q333 720 349 701 Z";
    private static final String LEG_R =
            "M423 723 Q448 699 486 727 L474 766 Q480 777 468 785 L455 808 C459 850 389 870 387 832 " +
            "Q384 814 403 794 L413 774 Q405 751 418 747 Z";
    private static final String HAND =
            "M323 509 Q317 497 317 477 Q304 461 311 454 Q304 449 313 442 L307 429 Q286 428 291 420 " +
            "Q292 417 306 420 Q288 404 295 400 Q297 398 313 410 Q297 389 306 387 " +
            "Q310 384 326 406 Q315 382 325 384 Q331 384 339 410 Q355 392 354 409 " +
            "L350 423 Q361 422 358 435 Q373 438 371 450 L383 459 L382 504 Q351 526 323 509 Z";
    private static final String HEART =
            "M0 16 C-5 11 -24 -1 -16 -12 Q-9 -20 0 -9 Q11 -21 18 -10 C24 0 6 12 0 16 Z";

    // Draw a temporary joint matte. Adjacent edge colours are extended into the
    // occluded area once, so moving a joint cannot expose a second outline.
    static final int MATTE = 0xff00ff00;
    final void paintBack() {
        part("M0 0 L887 0 L887 887 L0 887 Z");
        flat("M456 91 Q454 13 551 29 Q608 34 600 111 L518 138 L483 99 Z", MATTE);
        flat("M264 345 L300 311 Q296 266 339 202 Q409 73 564 95 Q683 97 714 298 " +
                "L718 328 L765 371 L761 392 L719 399 L646 401 L621 382 L592 354 L357 354 L327 383 L267 369 Z", MATTE);
        flat("M659 520 Q680 490 712 487 Q741 480 754 451 L769 450 Q792 520 727 560 Q720 592 721 618 " +
                "Q708 666 657 684 L606 625 L686 605 L683 573 L653 553 Z", MATTE);
        flat("M310 781 L339 698 L405 702 L395 766 L392 796 L410 744 L421 714 L491 721 L478 790 Q452 866 388 848 L385 816 Q378 859 318 843 Z", MATTE);
        if (!night) flat("M285 401 L303 382 L336 381 L342 396 L359 402 L364 425 L374 464 L334 483 L286 435 Z", MATTE);
        if (night) {
            flat("M314 509 L349 442 Q383 398 431 421 L476 481 L503 508 L474 607 L413 621 L344 560 L308 540 Z", MATTE);
            flat("M372 547 L496 551 Q494 611 437 619 L406 620 Q369 596 372 547 Z", 0xffefdeea);
            flat("M386 561 L493 550 L482 583 Q434 613 403 600 Z", 0xffdcbed6);
        }
    }

    static void padJoints(int[] pixels) {
        int n = 887;
        boolean[] masked = new boolean[pixels.length];
        for (int i=0; i<pixels.length; i++) masked[i] = pixels[i] == MATTE;
        // The wall behind the shoes is horizontally continuous at each height.
        for (int y = 732; y <= 856; y++) {
            int left = pixels[y*n+301], right = pixels[y*n+497];
            for (int x=305; x<492; x++) {
                if (pixels[y*n+x]!=MATTE) continue;
                int anchor = blend(left, right, (x-300)*256/200);
                int grain = pixels[y*n+300-(x-300)%62];
                pixels[y*n+x]=blend(anchor, grain, y<770 ? 25 : 104);
            }
        }
        // A pair of linear sweeps interpolates across each matte. Mixing the two
        // directions at corners avoids long vertical or horizontal streaks.
        int[] height = new int[n];
        int[] next = new int[n];
        for (int y=1; y<n-1; y++) {
            int start = 0, end = 0;
            for (int x=1; x<n-1; x++) {
                int i=y*n+x;
                if (pixels[i]!=MATTE) continue;
                if (x>=end) {
                    start=x-1;
                    end=x+1;
                    while (end<n-1 && pixels[y*n+end]==MATTE) end++;
                }
                if (y>=next[x]) {
                    height[x]=y-1;
                    next[x]=y+1;
                    while (next[x]<n-1 && pixels[next[x]*n+x]==MATTE) next[x]++;
                }
                int horizontal=blend(pixels[y*n+start],pixels[y*n+end],256*(x-start)/(end-start));
                int vertical=blend(pixels[height[x]*n+x],pixels[next[x]*n+x],256*(y-height[x])/(next[x]-height[x]));
                int dx=Math.min(x-start,end-x), dy=Math.min(y-height[x],next[x]-y);
                pixels[i]=blend(horizontal,vertical,256*dx*dx/(dx*dx+dy*dy));
            }
        }
        // Filter the padded area only, leaving the illustrated scenery sharp.
        for (int stride : new int[]{1,n,-1,-n}) {
            int start=stride<0 ? pixels.length - n - 1 : n;
            int stop=stride<0 ? n : pixels.length - n - 1;
            int step=stride<0 ? -1 : 1;
            for(int i=start;i!=stop;i+=step) {
                if (masked[i]) pixels[i]=blend(pixels[i],pixels[i-stride],200);
            }
        }
    }
    private static int blend(int a,int b,int q) {
        int u=256-q;
        int rb=((a&0xff00ff)*u+(b&0xff00ff)*q)>>>8;
        int g=((a&0xff00)*u+(b&0xff00)*q)>>>8;
        return 0xff000000 | (rb&0xff00ff) | (g&0xff00);
    }

    final void drawPose(WindowMotion p, double t, double touchAge) {
        backdrop();
        push();
        joint(p.tail, 676, 623);
        part(TAIL);
        pop();
        push();
        joint(p.footA, 373, 716);
        part(LEG_L);
        pop();
        push();
        joint(p.footB, 452, 722);
        part(LEG_R);
        pop();

        part("M296 668 L490 660 L493 727 Q458 696 422 722 Q406 736 390 718 Q361 699 344 706 L337 717 L316 713 Z");
        // Bodice shifts less than the head. Its lower edge stays tucked into the waistband.
        push();
        move(p.lean * .38f, p.lift * .39f);
        if (!night) part("M378 454 Q405 420 447 410 L535 421 L563 462 L546 547 L415 549 L378 509 Z");
        flat("M351 354 Q390 380 468 398 L453 427 Q428 425 403 417 L381 415 Q356 398 351 354 Z",0xff393d79);
        flat("M446 405 L511 403 L499 431 L456 438 Z",0xffd99a99);
        pop();
        push();
        move(p.lean, p.lift);
        joint(p.nod, 474, 418);
        push();
        joint(p.curl, 568, 116);
        part(CURL);
        pop();
        part(CROWN);
        expression(p, t);
        pop();
        push();
        if (night) {
            joint(-p.squeeze * .27f, 440, 520);
            move(0, -p.squeeze);
            toy();
            flat("M311 522 Q326 518 336 533 L334 563 Q313 563 311 542 Z", 0xff2f3866);

            part("M315 523 Q326 512 341 521 Q347 518 353 521 L353 527 Q372 526 361 537 Q370 542 362 546 Q368 551 359 552 Q358 561 340 557 L329 564 Q316 562 315 541 Z");
            part("M454 521 Q486 520 503 510 L530 495 Q551 547 469 570 L432 570 L430 560 Q412 569 405 558 Q397 554 404 551 Q392 545 403 541 Q394 535 415 534 Q406 523 418 525 L429 531 Q432 522 443 523 Z");
        } else {
            joint(p.wave, 351, 492);
            part(HAND);
        }
        pop();
        if (p.love > 0) {
            for (int i = 0; i < 3; i++) {
                push();
                move((float) (222 + 35 * i + 12 * Math.sin(t * 4 + i)),
                     (float) (316 - touchAge * 102 - (i % 2) * 46));
                joint(i == 0 ? -18 : 14, 0, 0);
                flat(HEART, ((int) (235 * p.love) << 24) | (i == 1 ? 0xffb0be : 0xf97997));
                pop();
            }
        }
    }

    private void expression(WindowMotion p, double t) {
        // The eyelids are drawn above the separately masked iris and below the hairline.
        eye(false, p.wink, p.gaze, t);
        eye(true, p.blink, p.gaze, t);
        if (p.love > 0) {
            int pink = ((int) (46 * p.love) << 24) | 0xf15f61;
            for (int r=1; r<=4; r++) {
                int tint = ((pink >>> 26) << 24) | 0xf15f61;
                oval(390, 349, 10+4*r, 5+2*r, tint);
                oval(511, 353, 11+4*r, 5+2*r, tint);
            }
        }
        if (!night) {
            float smile = Math.min(1, p.smile + .5f);
            float h = smile * 21 + (float) (1.6 * Math.sin(t * 4));
            oval(445, 355, 21, 17, 0xffffe5df);
            curve(0xff913d49, 0, 429, 347, 434, 350 + h, 457, 350 + h, 461, 347);
            curve(0xffff9991, 0, 431, 348, 438, 350 + h, 454, 350 + h, 459, 348);
            curve(0xffa84e55, 0, 429, 347, 438, 346, 441, 340, 461, 347);
            curve(0xff753840, 1.9f, 429, 347, 434, 350 + h, 457, 350 + h, 461, 347);
            curve(0xff753840, 1.7f, 429, 347, 442, 348, 437, 340, 448, 345);
            curve(0xff753840, 1.7f, 448, 345, 453, 346, 456, 349, 461, 347);
        }
    }

    private void eye(boolean right, float close, float gaze, double t) {
        float x = right ? 486 : 364, w = right ? 77 : 59;
        float y = right ? 326 : 324;
        float cx = right ? 512 : 404;
        float open = 1 - close;
        if (close > 0) {
            flat(right ? "M482 305 Q494 274 517 280 L541 287 L558 302 L565 319 L561 328 L547 338 Q517 346 486 326 Z"
                    : "M360 313 L367 302 L379 287 Q393 278 405 281 Q421 277 424 303 L422 326 L379 338 Q366 335 360 314 Z",
                    0xffffe6e1);
        }
        if (open > .02f) {
            push();
            reveal(x, y - 48 * open, w, 48 * open + 16);
            texture(right ? "M490 307 Q506 291 526 301 L538 313 L530 332 L520 335 L489 327 Z"
                    : "M383 310 Q395 294 414 299 L421 313 L416 326 L388 332 Z", -gaze, 0);
            float glint = (float) (1.9 + .65 * Math.sin(3.66 * t));
            oval(cx + gaze + 5, 310, glint, glint, 0xeeffffff);
            oval(cx + gaze - 8, 322, 1.5f, 1.5f, 0xccc3efff);
            pop();
        }
        if (close > .01f) {
            // Repaint the visible eye through a moving lid aperture.
            float lid = y - (right ? 34 : 35) * open;
            if (open > .04f) {
                push();
                reveal(x - 6, lid, w + 12, (y + 14) - lid);
                part(right ? "M484 304 Q493 277 519 285 L542 293 L565 325 Q548 351 515 334 L487 327 Z"
                        : "M358 317 Q388 273 417 287 L423 305 L419 325 L377 337 Z");
                pop();
            }
            float arc = 3 + 11 * close;
            float end = (right ? 21 : 17) * open;
            int ink = 0xff221931;
            curve(ink, 5.9f, x + 4, lid + (right ? 5 : 19) * open, x + w * .34f, lid - arc,
                    x + w * .77f, lid - arc, x + w - 5, lid + (right ? end : open * 6));
            if (right) {
                curve(ink, 2.9f, 541, lid + end - 8, 553, lid + end - 1, 557, lid + end + 5, 563, lid + end + 2);
            } else {
                curve(ink, 2.8f, 378, lid - 3, 375, lid - 1, 368, lid, 362, lid - 3);
            }
        }
    }
}
