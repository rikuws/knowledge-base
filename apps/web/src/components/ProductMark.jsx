import { Hexagon } from "@phosphor-icons/react";

export function ProductMark({ logoSrc = "", size = 26 }) {
  if (logoSrc) {
    return (
      <img
        alt=""
        aria-hidden="true"
        className="product-mark-image"
        height={size}
        src={logoSrc}
      />
    );
  }
  return <Hexagon aria-hidden="true" size={size} weight="bold" />;
}
