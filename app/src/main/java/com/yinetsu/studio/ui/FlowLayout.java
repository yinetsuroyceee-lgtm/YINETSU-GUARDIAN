package com.yinetsu.studio.ui;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

/**
 * Minimal flow layout: children are placed left to right and wrap to the next
 * line when they no longer fit.
 *
 * Yinetsu uses it for the scanner chip rows (DATA TYPE / SEARCH MODE) so the
 * labels stay readable instead of being squeezed into eight tiny columns.
 */
public class FlowLayout extends ViewGroup {

    private int horizontalGap = 0;
    private int verticalGap = 0;

    public FlowLayout(Context context) {
        super(context);
    }

    /** Gap between chips and between wrapped rows, in pixels. */
    public void setGaps(int horizontal, int vertical) {
        horizontalGap = Math.max(0, horizontal);
        verticalGap = Math.max(0, vertical);
        requestLayout();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int available = Math.max(0, width - getPaddingLeft() - getPaddingRight());
        int x = 0;
        int y = 0;
        int lineHeight = 0;
        int childWidthSpec = MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST);
        int childHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child.getVisibility() == View.GONE) continue;
            measureChild(child, childWidthSpec, childHeightSpec);
            int cw = child.getMeasuredWidth();
            int ch = child.getMeasuredHeight();
            if (x > 0 && x + cw > available) {
                x = 0;
                y += lineHeight + verticalGap;
                lineHeight = 0;
            }
            x += cw + horizontalGap;
            if (ch > lineHeight) lineHeight = ch;
        }
        int height = y + lineHeight + getPaddingTop() + getPaddingBottom();
        setMeasuredDimension(resolveSize(width, widthMeasureSpec), resolveSize(height, heightMeasureSpec));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int left = getPaddingLeft();
        int available = Math.max(0, getWidth() - getPaddingLeft() - getPaddingRight());
        int x = left;
        int y = getPaddingTop();
        int lineHeight = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child.getVisibility() == View.GONE) continue;
            int cw = child.getMeasuredWidth();
            int ch = child.getMeasuredHeight();
            if (x > left && x + cw > left + available) {
                x = left;
                y += lineHeight + verticalGap;
                lineHeight = 0;
            }
            child.layout(x, y, x + cw, y + ch);
            x += cw + horizontalGap;
            if (ch > lineHeight) lineHeight = ch;
        }
    }
}
